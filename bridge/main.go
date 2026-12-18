// bridge-manager: legt auf dem VPS pro Zielserver einen Hostnamen (Label unter der Bruecken-Domain) an, hinter dem Caddy das
// Signaling an das Ziel weiterreicht (Signaling-Bruecke fuer Konsolen; Cloudflare-Proxy davor).
// POST /bridge {host, port, scheme, signalingPort, ip} -> {host, port}. Anonym (Begrenzung je Absender); ein optionales Token
// ("Authorization: Bearer <token>") nimmt von der Begrenzung neuer Ziele aus. Jedes Ziel wird vorab auf NetherNet-Signaling geprueft.
// Siehe docs/BRUECKE-PLAN.md.
package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

type Request struct {
	Host          string `json:"host"`
	Port          int    `json:"port"`
	Scheme        string `json:"scheme"`
	SignalingPort int    `json:"signalingPort"`
	IP            string `json:"ip"`
}

type Response struct {
	Host string `json:"host"`
	Port int    `json:"port"`
}

// Entry ist ein gespeichertes Ziel mit seinem Bruecken-Label.
type Entry struct {
	Dial     string    `json:"dial"`      // validierte IP:Port, die Caddy anwaehlt
	Scheme   string    `json:"scheme"`    // http oder https
	Name     string    `json:"name"`      // Hostname des Ziels, leer bei reiner IP
	Label    string    `json:"label"`     // Label unter der Bruecken-Domain
	LastUsed time.Time `json:"last_used"` // fuer die Aufraeumung
}

type Manager struct {
	mu         sync.Mutex
	entries    map[string]*Entry // Schluessel: scheme|dial|name
	statePath  string
	caddy      string // Admin-URL, z. B. http://127.0.0.1:2019
	domain     string // Bruecken-Domain, die Konsole wird zu <label>.<domain>:<listenPort> uebergeben
	listenPort int    // Port des Caddy-Servers (ein von Cloudflare proxyter HTTPS-Port, z. B. 8443)
	serverName string // Name des Caddy-Servers in der Konfiguration
	certFile   string // Cloudflare-Origin-Zertifikat (Wildcard fuer die Domain)
	keyFile    string
	maxTargets int
	maps       map[netip.AddrPort]string // eigene oeffentliche Adresse:Port -> Ziel hinter dem Tunnel (vom Betreiber konfiguriert)
	deny       []netip.Prefix
	lookup     func(string) ([]netip.Addr, error)
	newLabel   func() string
	client     *http.Client
	probe      func(e *Entry) error // prueft, ob das Ziel wirklich NetherNet-Signaling spricht
	reqs       *limiter             // Anfragen je Absender und Minute
	creates    *limiter             // neue Ziele je Absender und Stunde
	newGlobal  *limiter             // neue Ziele aller Absender zusammen pro Stunde
	global     *limiter             // alle Anfragen zusammen
	// allowUnverified erlaubt HTTPS-Ziele ohne Hostnamen (Caddy prueft dann kein Zertifikat).
	allowUnverified bool
}

var denyNets = []string{
	"0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
	"192.0.0.0/24", "192.168.0.0/16", "198.18.0.0/15", "224.0.0.0/4", "240.0.0.0/4",
	"::/128", "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
	"::/96", "64:ff9b::/96", "64:ff9b:1::/48", "2002::/16", "2001::/32", "2001:db8::/32", "fec0::/10",
}

// Hostnamen strikt: keine Platzhalter ({env.X}), Doppelpunkte oder Leerzeichen (Caddy ersetzt Platzhalter in Headern).
var hostRe = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$`)

// limiter zaehlt je Schluessel (Absender) die Treffer in einem Zeitfenster.
type limiter struct {
	mu     sync.Mutex
	window time.Duration
	max    int
	m      map[string]*struct {
		start time.Time
		n     int
	}
}

func newLimiter(window time.Duration, max int) *limiter {
	return &limiter{window: window, max: max, m: map[string]*struct {
		start time.Time
		n     int
	}{}}
}

func (l *limiter) allow(key string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	if len(l.m) > 10000 { // Speicher begrenzen: abgelaufene Eintraege raeumen
		for k, v := range l.m {
			if now.Sub(v.start) > l.window {
				delete(l.m, k)
			}
		}
	}
	v := l.m[key]
	if v == nil || now.Sub(v.start) > l.window {
		v = &struct {
			start time.Time
			n     int
		}{start: now}
		l.m[key] = v
	}
	v.n++
	return v.n <= l.max
}

// probeTarget fragt GET /v1/join am festgehaltenen Ziel ab (wie der Proxy) und verlangt eine NetherNet-Antwort. So ist die Bruecke
// kein allgemeiner Vermittler: nur Server, die NetherNet-Signaling sprechen, bekommen einen Namen.
func probeTarget(e *Entry) error {
	d := &net.Dialer{Timeout: 5 * time.Second}
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return d.DialContext(ctx, network, e.Dial)
		},
		TLSClientConfig:     &tls.Config{ServerName: e.Name, InsecureSkipVerify: e.Name == ""},
		TLSHandshakeTimeout: 5 * time.Second,
		DisableKeepAlives:   true,
	}
	c := &http.Client{Transport: tr, Timeout: 8 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	ip, port, _ := net.SplitHostPort(e.Dial)
	resp, err := c.Get(e.Scheme + "://" + net.JoinHostPort(cmp.Or(e.Name, ip), port) + "/v1/join")
	if err != nil {
		return errors.New("ziel antwortet nicht")
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	var info struct {
		Protocol *int `json:"protocol"`
		Version  string
	}
	if resp.StatusCode != 200 || json.Unmarshal(b, &info) != nil || info.Protocol == nil || *info.Protocol <= 0 {
		return errors.New("ziel spricht kein NetherNet-Signaling")
	}
	return nil
}

func randomLabel() string {
	b := make([]byte, 6)
	rand.Read(b)
	return "t-" + hex.EncodeToString(b)
}

// allowOwn: nur fuer Tests auf dem eigenen Server (Flag -allow-own-addresses); hebt die automatische Sperre der eigenen Adressen auf.
var allowOwn bool

func NewManager(statePath, caddy, domain string, listenPort, maxTargets int, extraDeny []string) (*Manager, error) {
	if !hostRe.MatchString(domain) {
		return nil, fmt.Errorf("domain %q ungueltig", domain)
	}
	m := &Manager{
		entries: map[string]*Entry{}, statePath: statePath, caddy: caddy, domain: domain, listenPort: listenPort,
		serverName: "bridge", certFile: "/etc/caddy/certs/cf-origin-cert.pem", keyFile: "/etc/caddy/certs/cf-origin-key.pem",
		maxTargets: maxTargets, newLabel: randomLabel, probe: probeTarget,
		reqs: newLimiter(time.Minute, 30), creates: newLimiter(time.Hour, 10), newGlobal: newLimiter(time.Hour, 100), global: newLimiter(time.Minute, 600),
		client: &http.Client{Timeout: 10 * time.Second},
		lookup: func(h string) ([]netip.Addr, error) {
			ips, err := net.LookupIP(h)
			var out []netip.Addr
			for _, ip := range ips {
				if a, ok := netip.AddrFromSlice(ip); ok {
					out = append(out, a.Unmap())
				}
			}
			return out, err
		},
	}
	for _, s := range append(append([]string{}, denyNets...), extraDeny...) {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			a, e2 := netip.ParseAddr(s)
			if e2 != nil {
				return nil, fmt.Errorf("deny %q: %w", s, err)
			}
			p = netip.PrefixFrom(a, a.BitLen())
		}
		m.deny = append(m.deny, p)
	}
	// Eigene Adressen des Servers sind als Ziel gesperrt (sonst liesse sich die Bruecke auf den eigenen Server richten).
	// shortcut: nur Adressen der Netzwerkschnittstellen; haengt die oeffentliche IP nicht an einer Schnittstelle (NAT bei manchen Clouds), -deny <ip> setzen.
	if addrs, err := net.InterfaceAddrs(); err == nil && !allowOwn {
		for _, a := range addrs {
			if p, err := netip.ParsePrefix(a.String()); err == nil {
				m.deny = append(m.deny, netip.PrefixFrom(p.Addr().Unmap(), p.Addr().Unmap().BitLen()))
			}
		}
	}
	if b, err := os.ReadFile(statePath); err == nil {
		if err := json.Unmarshal(b, &m.entries); err != nil {
			return nil, fmt.Errorf("state: %w", err)
		}
		for k, e := range m.entries { // Eintraege der alten Port-Fassung haben kein Label
			if e.Label == "" {
				delete(m.entries, k)
			}
		}
	}
	return m, nil
}

func (m *Manager) save() error {
	b, _ := json.MarshalIndent(m.entries, "", "  ")
	tmp := m.statePath + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, m.statePath)
}

func (m *Manager) allowedPort(p int) bool { return p >= 1024 && p <= 65535 && p != 2019 }

// resolve prueft Ziel und liefert die IP, die Caddy anwaehlen soll (gegen DNS-Rebinding fest gepinnt).
func (m *Manager) resolve(r Request) (netip.Addr, string, error) {
	if r.Scheme != "http" && r.Scheme != "https" {
		return netip.Addr{}, "", errors.New("scheme muss http oder https sein")
	}
	if !m.allowedPort(r.SignalingPort) || !m.allowedPort(r.Port) {
		return netip.Addr{}, "", errors.New("port ausserhalb 1024-65535")
	}
	name := strings.ToLower(strings.TrimSpace(r.Host))
	var cands []netip.Addr
	if r.IP != "" {
		a, err := netip.ParseAddr(r.IP)
		if err != nil {
			return netip.Addr{}, "", errors.New("ip ungueltig")
		}
		cands = []netip.Addr{a.Unmap()}
	} else if a, err := netip.ParseAddr(name); err == nil {
		cands, name = []netip.Addr{a.Unmap()}, ""
	} else if name != "" {
		var e error
		if cands, e = m.lookup(name); e != nil || len(cands) == 0 {
			return netip.Addr{}, "", errors.New("host nicht aufloesbar")
		}
	} else {
		return netip.Addr{}, "", errors.New("host oder ip fehlt")
	}
	if name != "" && net.ParseIP(name) == nil && (len(name) > 253 || !hostRe.MatchString(name)) {
		return netip.Addr{}, "", errors.New("hostname ungueltig")
	}
	if _, mapped := m.maps[netip.AddrPortFrom(cands[0], uint16(r.SignalingPort))]; mapped && len(cands) == 1 {
		if r.Scheme != "http" {
			return netip.Addr{}, "", errors.New("dieses Ziel spricht nur http")
		}
		return cands[0], "", nil // vom Betreiber abgebildete Adresse: nicht gesperrt, das Ziel liegt hinter dem Tunnel
	}
	for _, a := range cands { // jede Adresse muss oeffentlich sein
		if !a.IsGlobalUnicast() || a.IsPrivate() {
			return netip.Addr{}, "", errors.New("adresse nicht erlaubt")
		}
		for _, p := range m.deny {
			if p.Contains(a) {
				return netip.Addr{}, "", errors.New("adresse nicht erlaubt")
			}
		}
	}
	if net.ParseIP(name) != nil {
		name = ""
	}
	if r.Scheme == "https" && name == "" && !m.allowUnverified {
		return netip.Addr{}, "", errors.New("https braucht einen Hostnamen zur Zertifikatspruefung")
	}
	return cands[0], name, nil
}

func (m *Manager) fqdn(e *Entry) string { return e.Label + "." + m.domain }

func (m *Manager) routeJSON(e *Entry) map[string]any {
	ip, port, _ := net.SplitHostPort(e.Dial)
	rp := map[string]any{
		"handler":   "reverse_proxy",
		"upstreams": []any{map[string]any{"dial": e.Dial}},
		"headers": map[string]any{
			// Cookies und Anmeldedaten gehoeren dem Besucher der Domain, nicht dem fremden Server
			"request": map[string]any{
				"set":    map[string]any{"Host": []string{net.JoinHostPort(cmp.Or(e.Name, ip), port)}},
				"delete": []string{"Cookie", "Authorization", "Proxy-Authorization"},
			},
			// Die Antworten fremder Server duerfen unter der Bruecken-Domain nichts ausrichten: keine Cookies, nichts ausfuehrbar
			"response": map[string]any{
				"delete": []string{"Set-Cookie"},
				"set": map[string]any{
					"Content-Security-Policy": []string{"default-src 'none'; sandbox"},
					"X-Content-Type-Options":  []string{"nosniff"},
				},
			},
		},
	}
	if e.Scheme == "https" {
		tls := map[string]any{"server_name": e.Name}
		if e.Name == "" {
			// nur mit -allow-unverified-https-ip; Caddy kann bei reiner IP die Kette nicht ohne Namen pruefen
			tls = map[string]any{"insecure_skip_verify": true}
		}
		rp["transport"] = map[string]any{"protocol": "http", "tls": tls}
	}
	// Nur das NetherNet-Signaling (belegt durch den Mojang-Leitfaden und den Geyser-Bytecode): GET /v1/join (Serverinfo)
	// und POST /v1/join/<id> (SDP-Austausch, hoechstens 1 MiB). Alles andere faellt auf die 404-Route.
	host := []string{m.fqdn(e)}
	return map[string]any{
		"match": []any{
			map[string]any{"host": host, "method": []string{"GET"}, "path": []string{"/v1/join"}},
			map[string]any{"host": host, "method": []string{"POST"}, "path": []string{"/v1/join/*"}},
		},
		"handle":   []any{map[string]any{"handler": "request_body", "max_size": 1 << 20}, rp},
		"terminal": true,
	}
}

// serverJSON: ein eigener Caddy-Server (eigener Port, beruehrt die uebrigen Seiten nicht) mit einer Route je Ziel.
// Zertifikat: das per Tag "bridge" geladene Cloudflare-Origin-Wildcard; kein automatisches HTTPS (Cloudflare verbindet sich per SNI).
func (m *Manager) serverJSON() map[string]any {
	labels := make([]*Entry, 0, len(m.entries))
	for _, e := range m.entries {
		labels = append(labels, e)
	}
	slices.SortFunc(labels, func(a, b *Entry) int { return strings.Compare(a.Label, b.Label) })
	routes := []any{}
	for _, e := range labels {
		routes = append(routes, m.routeJSON(e))
	}
	routes = append(routes, map[string]any{"handle": []any{map[string]any{"handler": "static_response", "status_code": 404}}})
	return map[string]any{
		"listen":                  []string{fmt.Sprintf(":%d", m.listenPort)},
		"automatic_https":         map[string]any{"disable": true},
		"routes":                  routes,
		"tls_connection_policies": []any{map[string]any{"certificate_selection": map[string]any{"any_tag": []string{"bridge"}}}},
	}
}

func (m *Manager) caddyDo(method, path string, body any, out any) error {
	var rd *bytes.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	} else {
		rd = bytes.NewReader(nil)
	}
	req, _ := http.NewRequest(method, m.caddy+path, rd)
	req.Header.Set("Content-Type", "application/json")
	resp, err := m.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	var buf bytes.Buffer
	buf.ReadFrom(resp.Body)
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("caddy %s %s: %s %s", method, path, resp.Status, strings.TrimSpace(buf.String()))
	}
	if out != nil {
		return json.Unmarshal(buf.Bytes(), out)
	}
	return nil
}

// ensureCert laedt das Origin-Zertifikat mit dem Tag "bridge", falls Caddy es nicht (mehr) kennt.
func (m *Manager) ensureCert() error {
	var files []map[string]any
	const path = "/config/apps/tls/certificates/load_files"
	_ = m.caddyDo("GET", path, nil, &files) // null oder Fehler: noch keine Liste
	for _, f := range files {
		if f["certificate"] == m.certFile {
			return nil
		}
	}
	entry := map[string]any{"certificate": m.certFile, "key": m.keyFile, "tags": []string{"bridge"}}
	if files == nil {
		return m.caddyDo("PUT", path, []any{entry}, nil)
	}
	return m.caddyDo("POST", path, entry, nil)
}

// push schreibt den ganzen Bruecken-Server nach Caddy (Aufrufer haelt m.mu).
func (m *Manager) push() error {
	if err := m.ensureCert(); err != nil {
		return err
	}
	// Caddy: PUT legt nur neu an (409, wenn es den Schluessel gibt), PATCH ersetzt einen vorhandenen Wert
	path := "/config/apps/http/servers/" + m.serverName
	var cur map[string]any
	method := "PUT"
	if m.caddyDo("GET", path, nil, &cur) == nil && cur != nil {
		method = "PATCH"
	}
	return m.caddyDo(method, path, m.serverJSON(), nil)
}

var errInternal = errors.New("interner Fehler, bitte spaeter erneut")

// Create liefert den Hostnamen fuer ein Ziel (gleiche Anfrage, gleicher Name). client ist der Absender (Begrenzung neuer Ziele),
// trusted (gueltiges Token) ist davon ausgenommen.
func (m *Manager) Create(r Request, client string, trusted bool) (Response, error) {
	ip, name, err := m.resolve(r)
	if err != nil {
		return Response{}, err
	}
	key := r.Scheme + "|" + netip.AddrPortFrom(ip, uint16(r.SignalingPort)).String() + "|" + name
	m.mu.Lock()
	if e, ok := m.entries[key]; ok {
		e.LastUsed = time.Now()
		_ = m.save()
		resp := Response{Host: m.fqdn(e), Port: m.listenPort}
		m.mu.Unlock()
		return resp, nil
	}
	m.mu.Unlock()
	if !trusted && !m.creates.allow(client) {
		return Response{}, errors.New("zu viele neue Ziele von dieser Adresse, bitte spaeter erneut")
	}
	if !trusted && !m.newGlobal.allow("*") {
		return Response{}, errors.New("derzeit zu viele neue Ziele, bitte spaeter erneut")
	}
	dial := netip.AddrPortFrom(ip, uint16(r.SignalingPort))
	cand := &Entry{Dial: dial.String(), Scheme: r.Scheme, Name: name}
	if up, ok := m.maps[dial]; ok {
		cand.Dial = up
	}
	if err := m.probe(cand); err != nil { // ohne Sperre: kann bis zu 8 s dauern
		return Response{}, err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if e, ok := m.entries[key]; ok { // inzwischen von einer parallelen Anfrage angelegt
		return Response{Host: m.fqdn(e), Port: m.listenPort}, nil
	}
	if len(m.entries) >= m.maxTargets && !m.evictIdle() {
		return Response{}, errors.New("zu viele Ziele")
	}
	cand.Label, cand.LastUsed = m.newLabel(), time.Now()
	for _, e := range m.entries {
		if e.Label == cand.Label {
			return Response{}, errors.New("Label belegt, bitte erneut versuchen")
		}
	}
	m.entries[key] = cand
	if err := m.push(); err != nil {
		delete(m.entries, key)
		log.Print("caddy: ", err) // Einzelheiten nur ins Log, nicht an den Aufrufer
		return Response{}, errInternal
	}
	if err := m.save(); err != nil {
		log.Print("zustand: ", err)
		return Response{}, errInternal
	}
	return Response{Host: m.fqdn(cand), Port: m.listenPort}, nil
}

// evictIdle verdraengt (Aufrufer haelt m.mu) das am laengsten ungenutzte Ziel, falls es seit ueber einem Tag nicht angefragt wurde;
// aktive Ziele bleiben. So blockiert ein Ansturm von Eintraegen die Bruecke nicht dauerhaft.
func (m *Manager) evictIdle() bool {
	var oldestKey string
	var oldest *Entry
	for k, e := range m.entries {
		if oldest == nil || e.LastUsed.Before(oldest.LastUsed) {
			oldestKey, oldest = k, e
		}
	}
	if oldest == nil || time.Since(oldest.LastUsed) < 24*time.Hour {
		return false
	}
	delete(m.entries, oldestKey)
	return true
}

// Reconcile raeumt alte Ziele auf und stellt den Caddy-Server wieder her (ein Caddy-Reload loescht dynamische Server).
func (m *Manager) Reconcile(maxAge time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	changed := false
	for k, e := range m.entries {
		if time.Since(e.LastUsed) > maxAge {
			delete(m.entries, k)
			changed = true
		}
	}
	// Caddy antwortet auf einen fehlenden Server mit 200 und "null", nicht mit einem Fehler
	var cur map[string]any
	if changed || m.caddyDo("GET", "/config/apps/http/servers/"+m.serverName, nil, &cur) != nil || cur == nil {
		if err := m.push(); err != nil {
			log.Print("caddy: ", err)
		}
	} else if err := m.ensureCert(); err != nil {
		log.Print("zertifikat: ", err)
	}
	_ = m.save()
}

// clientIP: hinter Cloudflare/Caddy (Verbindung von 127.0.0.1) zaehlt CF-Connecting-IP, sonst die Verbindungsadresse.
func clientIP(r *http.Request) string {
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if a, err := netip.ParseAddr(host); err == nil && a.IsLoopback() {
		if h, err := netip.ParseAddr(strings.TrimSpace(r.Header.Get("CF-Connecting-IP"))); err == nil {
			host = h.String()
		}
	}
	// IPv6: ein Absender hat ein ganzes /64, also zaehlt das Netz (sonst liesse sich die Begrenzung mit frischen Adressen umgehen)
	if a, err := netip.ParseAddr(host); err == nil && a.Is6() && !a.Is4In6() {
		if p, err := a.Prefix(64); err == nil {
			return p.String()
		}
	}
	return host
}

// Handler: ohne Token anonym (Begrenzung je Absender), mit gueltigem Token vertraut (keine Begrenzung neuer Ziele).
func (m *Manager) Handler(token string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /bridge", func(w http.ResponseWriter, r *http.Request) {
		client := clientIP(r)
		if !m.global.allow("*") || !m.reqs.allow(client) {
			http.Error(w, "zu viele Anfragen", http.StatusTooManyRequests)
			return
		}
		trusted := false
		if got := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "); got != "" {
			if token == "" || subtle.ConstantTimeCompare([]byte(got), []byte(token)) != 1 {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			trusted = true
		}
		var req Request
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
			http.Error(w, "ungueltiges JSON", http.StatusBadRequest)
			return
		}
		resp, err := m.Create(req, client, trusted)
		if err != nil {
			log.Printf("abgelehnt: %v", err) // ohne Ziel und Absender im Log
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		json.NewEncoder(w).Encode(resp)
	})
	return mux
}

// parseMaps liest "oeffentliche-ip:port=host:port" (die eigene Adresse des Servers, die ueber den Tunnel zu einem Heimserver geleitet wird).
func parseMaps(list []string) (map[netip.AddrPort]string, error) {
	out := map[netip.AddrPort]string{}
	for _, item := range list {
		from, to, ok := strings.Cut(item, "=")
		src, err := netip.ParseAddrPort(from)
		if !ok || err != nil {
			return nil, fmt.Errorf("map %q: erwartet ip:port=host:port", item)
		}
		if _, err := netip.ParseAddrPort(to); err != nil {
			return nil, fmt.Errorf("map %q: Ziel %q ungueltig", item, to)
		}
		out[netip.AddrPortFrom(src.Addr().Unmap(), src.Port())] = to
	}
	return out, nil
}

// stringList ist ein wiederholbares String-Flag.
type stringList []string

func (s *stringList) String() string     { return strings.Join(*s, ",") }
func (s *stringList) Set(v string) error { *s = append(*s, v); return nil }

func main() {
	listen := flag.String("listen", "127.0.0.1:8480", "Adresse des Verwalters")
	tokenFile := flag.String("token-file", "", "optionale Datei mit einem Token (vertraeute Aufrufer ohne Begrenzung neuer Ziele)")
	state := flag.String("state", "/var/lib/bridge-manager/state.json", "Zustandsdatei")
	caddy := flag.String("caddy", "http://127.0.0.1:2019", "Caddy-Admin-URL")
	domain := flag.String("domain", "", "Bruecken-Domain (Pflicht; Ziele bekommen <label>.<domain>), z. B. example.com")
	port := flag.Int("port", 8443, "Port des Bruecken-Servers (von Cloudflare proxyter HTTPS-Port)")
	cert := flag.String("origin-cert", "/etc/caddy/certs/cf-origin-cert.pem", "Cloudflare-Origin-Zertifikat (Wildcard der Domain)")
	key := flag.String("origin-key", "/etc/caddy/certs/cf-origin-key.pem", "Schluessel dazu")
	maxT := flag.Int("max-targets", 500, "Obergrenze Ziele")
	deny := flag.String("deny", "", "weitere gesperrte Adressen, Komma getrennt (Adressen der Netzwerkschnittstellen sind immer gesperrt; die oeffentliche IP hinter NAT hier eintragen)")
	flag.BoolVar(&allowOwn, "allow-own-addresses", false, "NUR FUER TESTS: eigene Adressen des Servers als Ziel erlauben")
	var maps stringList
	flag.Var(&maps, "map", "eigene Adresse abbilden ip:port=host:port (wiederholbar): Anfragen fuer ip:port gehen an das Ziel hinter dem Tunnel")
	unver := flag.Bool("allow-unverified-https-ip", false, "HTTPS-Ziele ohne Hostnamen ohne Zertifikatspruefung erlauben (unsicher)")
	maxAge := flag.Duration("max-age", 30*24*time.Hour, "ungenutzte Ziele nach dieser Zeit entfernen")
	flag.Parse()
	var tok []byte
	if *tokenFile != "" {
		var err error
		if tok, err = os.ReadFile(*tokenFile); err != nil || len(strings.TrimSpace(string(tok))) < 16 {
			log.Fatal("Token fehlt oder zu kurz (mindestens 16 Zeichen): ", *tokenFile)
		}
	}
	var extra []string
	if *deny != "" {
		extra = strings.Split(*deny, ",")
	}
	if allowOwn {
		log.Print("WARNUNG: -allow-own-addresses ist an (nur fuer Tests)")
	}
	if *domain == "" {
		log.Fatal("-domain fehlt (die Domain, unter der die Bruecke ihre Namen vergibt)")
	}
	m, err := NewManager(*state, *caddy, *domain, *port, *maxT, extra)
	if err != nil {
		log.Fatal(err)
	}
	m.certFile, m.keyFile, m.allowUnverified = *cert, *key, *unver
	if m.maps, err = parseMaps(maps); err != nil {
		log.Fatal(err)
	}
	m.Reconcile(*maxAge)
	m.mu.Lock() // beim Start immer schreiben: geaenderte Routen (neue Fassung) sollen auch bei vorhandenem Caddy-Server gelten
	if err := m.push(); err != nil {
		log.Print("caddy: ", err)
	}
	m.mu.Unlock()
	go func() {
		for range time.Tick(time.Minute) {
			m.Reconcile(*maxAge)
		}
	}()
	log.Printf("lauscht auf %s, Bruecke *.%s:%d", *listen, *domain, *port)
	log.Fatal(http.ListenAndServe(*listen, m.Handler(strings.TrimSpace(string(tok)))))
}
