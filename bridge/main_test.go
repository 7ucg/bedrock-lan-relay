package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// fakeCaddy merkt sich Server und geladene Zertifikate wie die echte Admin-Schnittstelle.
type fakeCaddy struct {
	mu     sync.Mutex
	server json.RawMessage
	certs  []map[string]any
}

const loadFiles = "/config/apps/tls/certificates/load_files"

func newFake(t *testing.T) (*fakeCaddy, *httptest.Server) {
	f := &fakeCaddy{}
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		defer f.mu.Unlock()
		switch {
		case r.URL.Path == loadFiles && r.Method == "GET":
			json.NewEncoder(w).Encode(f.certs) // null, solange nichts geladen ist
		case r.URL.Path == loadFiles && r.Method == "PUT":
			json.NewDecoder(r.Body).Decode(&f.certs)
		case r.URL.Path == loadFiles && r.Method == "POST":
			var c map[string]any
			json.NewDecoder(r.Body).Decode(&c)
			f.certs = append(f.certs, c)
		case r.URL.Path == "/config/apps/http/servers/bridge" && r.Method == "PUT":
			if f.server != nil { // wie das echte Caddy: PUT legt nur neu an
				http.Error(w, `{"error":"key already exists: bridge"}`, http.StatusConflict)
				return
			}
			json.NewDecoder(r.Body).Decode(&f.server)
		case r.URL.Path == "/config/apps/http/servers/bridge" && r.Method == "PATCH":
			if f.server == nil {
				http.NotFound(w, r)
				return
			}
			f.server = nil
			json.NewDecoder(r.Body).Decode(&f.server)
		case r.URL.Path == "/config/apps/http/servers/bridge" && r.Method == "GET":
			if f.server == nil {
				w.Write([]byte("null")) // wie das echte Caddy: 200 und null
				return
			}
			w.Write(f.server)
		default:
			http.Error(w, "unerwartet "+r.Method+" "+r.URL.Path, 500)
		}
	}))
	t.Cleanup(s.Close)
	return f, s
}

func newMgr(t *testing.T, caddyURL string) *Manager {
	m, err := NewManager(filepath.Join(t.TempDir(), "state.json"), caddyURL, "bridge.example", 8443, 3, []string{"203.0.113.99"})
	if err != nil {
		t.Fatal(err)
	}
	m.probe = func(*Entry) error { return nil } // die echte Probe hat eigene Tests
	n := 0
	m.newLabel = func() string { n++; return "t-0" + string(rune('a'+n-1)) }
	m.lookup = func(h string) ([]netip.Addr, error) {
		switch h {
		case "game.example":
			return []netip.Addr{netip.MustParseAddr("8.8.4.4")}, nil
		case "evil.example":
			return []netip.Addr{netip.MustParseAddr("8.8.8.8"), netip.MustParseAddr("10.0.0.2")}, nil
		}
		return nil, http.ErrMissingFile
	}
	return m
}

func TestRejects(t *testing.T) {
	_, s := newFake(t)
	m := newMgr(t, s.URL)
	cases := map[string]Request{
		"loopback":         {IP: "127.0.0.1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"wireguard":        {IP: "10.0.0.2", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"linklocal":        {IP: "169.254.1.1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"cgnat":            {IP: "100.64.0.1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"v6 mapped":        {IP: "::ffff:192.168.1.5", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"eigene IP":        {IP: "203.0.113.99", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"ssh-port":         {IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 22},
		"admin-port":       {IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 2019},
		"scheme":           {IP: "8.8.8.8", Scheme: "ftp", Port: 19132, SignalingPort: 19132},
		"rebinding":        {Host: "evil.example", Scheme: "https", Port: 19132, SignalingPort: 19132},
		"unbekannt":        {Host: "nix.example", Scheme: "https", Port: 19132, SignalingPort: 19132},
		"leer":             {Scheme: "https", Port: 19132, SignalingPort: 19132},
		"platzhalter":      {Host: "{env.HOME}", IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"host mit port":    {Host: "a.example:80", IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"6to4":             {IP: "2002:808:808::1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"nat64":            {IP: "64:ff9b::a4d:1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"v6 privat":        {IP: "fd00::1", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"broadcast":        {IP: "255.255.255.255", Scheme: "http", Port: 19132, SignalingPort: 19132},
		"https ohne Namen": {IP: "8.8.8.8", Scheme: "https", Port: 19132, SignalingPort: 19132},
	}
	for name, r := range cases {
		_, err := m.Create(r, "c1", false)
		if err == nil {
			t.Errorf("%s: haette abgelehnt werden muessen", name)
		} else if strings.Contains(err.Error(), r.IP) && r.IP != "" {
			t.Errorf("%s: die Fehlermeldung nennt die Adresse: %v", name, err)
		}
	}
	if len(m.entries) != 0 {
		t.Fatal("abgelehnte Ziele duerfen nichts anlegen")
	}
}

func TestCreateIdempotentAndLimits(t *testing.T) {
	f, s := newFake(t)
	m := newMgr(t, s.URL)
	a, err := m.Create(Request{Host: "game.example", Scheme: "https", Port: 19132, SignalingPort: 19132}, "c1", false)
	if err != nil || a.Host != "t-0a.bridge.example" || a.Port != 8443 {
		t.Fatalf("a=%+v err=%v", a, err)
	}
	again, _ := m.Create(Request{Host: "game.example", Scheme: "https", Port: 19132, SignalingPort: 19132}, "c1", false)
	if again != a || len(m.entries) != 1 {
		t.Fatal("gleiche Anfrage muss denselben Namen liefern")
	}
	b, _ := m.Create(Request{IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false)
	if b.Host != "t-0b.bridge.example" {
		t.Fatalf("zweiter Name %s", b.Host)
	}
	if _, err := m.Create(Request{IP: "1.1.1.1", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false); err != nil {
		t.Fatal(err)
	}
	if _, err := m.Create(Request{IP: "1.0.0.1", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false); err == nil {
		t.Fatal("Obergrenze (3 Ziele) nicht durchgesetzt")
	}
	raw := string(f.server)
	for _, want := range []string{
		`"listen":[":8443"]`, `"host":["t-0a.bridge.example"]`, `"dial":"8.8.4.4:19132"`, `"server_name":"game.example"`, `"game.example:19132"`,
		`"host":["t-0b.bridge.example"]`, `"dial":"8.8.8.8:8080"`, `"any_tag":["bridge"]`, `"automatic_https":{"disable":true}`, `"status_code":404`,
	} {
		if !strings.Contains(raw, want) {
			t.Errorf("Server-JSON ohne %s: %s", want, raw)
		}
	}
	for _, want := range []string{`"method":["GET"]`, `"path":["/v1/join"]`, `"method":["POST"]`, `"path":["/v1/join/*"]`, `"max_size":1048576`} {
		if !strings.Contains(raw, want) {
			t.Errorf("Pfadbegrenzung fehlt %s: %s", want, raw)
		}
	}
	if strings.Count(raw, "transport") != 1 { // nur das https-Ziel hat einen TLS-Transport
		t.Errorf("http-Ziel darf keinen TLS-Transport haben: %s", raw)
	}
	if !strings.Contains(raw, `"delete":["Cookie","Authorization","Proxy-Authorization"]`) {
		t.Errorf("Anfrage-Header (Cookie, Authorization) werden nicht entfernt: %s", raw)
	}
	for _, want := range []string{`"delete":["Set-Cookie"]`, `"Content-Security-Policy":["default-src 'none'; sandbox"]`, `"X-Content-Type-Options":["nosniff"]`} {
		if !strings.Contains(raw, want) {
			t.Errorf("Antwort-Header fehlt %s", want)
		}
	}
	if len(f.certs) != 1 || f.certs[0]["certificate"] != m.certFile {
		t.Fatalf("Zertifikat nicht (genau einmal) geladen: %v", f.certs)
	}
}

func TestReconcileRestoresAndExpires(t *testing.T) {
	f, s := newFake(t)
	m := newMgr(t, s.URL)
	m.Create(Request{IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false)
	f.server, f.certs = nil, nil // Caddy-Reload loescht dynamische Server und nachgeladene Zertifikate
	m.Reconcile(time.Hour)
	if f.server == nil || len(f.certs) != 1 {
		t.Fatal("Server oder Zertifikat nicht wiederhergestellt")
	}
	f.certs = nil // nur das Zertifikat fehlt
	m.Reconcile(time.Hour)
	if len(f.certs) != 1 {
		t.Fatal("Zertifikat nicht nachgeladen")
	}
	for _, e := range m.entries {
		e.LastUsed = time.Now().Add(-48 * time.Hour)
	}
	m.Reconcile(time.Hour)
	if len(m.entries) != 0 || strings.Contains(string(f.server), "t-0a") {
		t.Fatalf("altes Ziel nicht entfernt: %s", f.server)
	}
	// Zustand ueberlebt einen Neustart
	r2, _ := m.Create(Request{IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false)
	m2, err := NewManager(m.statePath, s.URL, "bridge.example", 8443, 3, nil)
	if err != nil || len(m2.entries) != 1 {
		t.Fatalf("Zustand nicht geladen: %v", err)
	}
	for _, e := range m2.entries {
		if m2.fqdn(e) != r2.Host {
			t.Fatal("Name wechselt nach Neustart")
		}
	}
}

func TestOldPortStateIsDropped(t *testing.T) {
	_, s := newFake(t)
	m := newMgr(t, s.URL)
	m.entries["alt"] = &Entry{Dial: "1.1.1.1:80", Scheme: "http"} // Port-Fassung: kein Label
	m.entries["neu"] = &Entry{Dial: "1.0.0.1:80", Scheme: "http", Label: "t-x", LastUsed: time.Now()}
	if err := m.save(); err != nil {
		t.Fatal(err)
	}
	m2, err := NewManager(m.statePath, s.URL, "bridge.example", 8443, 3, nil)
	if err != nil || len(m2.entries) != 1 || m2.entries["neu"] == nil {
		t.Fatalf("entries=%v err=%v", m2.entries, err)
	}
	if _, err := NewManager(m.statePath, s.URL, "{evil}", 8443, 3, nil); err == nil {
		t.Fatal("ungueltige Domain nicht abgelehnt")
	}
}

func TestHandlerAnonymousTokenAndLimits(t *testing.T) {
	_, s := newFake(t)
	m := newMgr(t, s.URL)
	h := m.Handler("geheimes-token-1234")
	body := `{"ip":"8.8.8.8","scheme":"http","port":19132,"signalingPort":8080}`
	do := func(auth string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", "/bridge", strings.NewReader(body))
		r.RemoteAddr = "198.51.100.7:4000"
		if auth != "" {
			r.Header.Set("Authorization", auth)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}
	if do("Bearer falsch").Code != 401 {
		t.Fatal("ein falsches Token muss 401 geben")
	}
	w := do("") // anonym
	var resp Response
	json.NewDecoder(w.Body).Decode(&resp)
	if w.Code != 200 || resp.Host != "t-0a.bridge.example" || resp.Port != 8443 {
		t.Fatalf("anonym: code %d resp %+v", w.Code, resp)
	}
	if do("Bearer geheimes-token-1234").Code != 200 {
		t.Fatal("gueltiges Token abgelehnt")
	}
	m.reqs = newLimiter(time.Minute, 2)
	do("")
	do("")
	if do("").Code != 429 {
		t.Fatal("Ratenbegrenzung je Absender greift nicht")
	}
}

func TestAnonymousCreationLimitPerClientButNotForTrusted(t *testing.T) {
	_, s := newFake(t)
	m := newMgr(t, s.URL)
	m.maxTargets = 100
	m.creates = newLimiter(time.Hour, 2)
	mk := func(i int, client string, trusted bool) error {
		_, err := m.Create(Request{IP: netip.AddrFrom4([4]byte{8, 8, 8, byte(i)}).String(), Scheme: "http", Port: 19132, SignalingPort: 8080}, client, trusted)
		return err
	}
	if mk(1, "a", false) != nil || mk(2, "a", false) != nil {
		t.Fatal("die ersten Ziele muessen gehen")
	}
	if mk(3, "a", false) == nil {
		t.Fatal("Obergrenze neuer Ziele je Absender nicht durchgesetzt")
	}
	if mk(4, "b", false) != nil {
		t.Fatal("anderer Absender darf nicht betroffen sein")
	}
	if mk(5, "a", true) != nil {
		t.Fatal("Token-Aufrufer ist von der Begrenzung ausgenommen")
	}
	if mk(1, "a", false) != nil {
		t.Fatal("ein vorhandenes Ziel erneut abzufragen zaehlt nicht als neues Ziel")
	}
}

func TestFailedProbeCreatesNothing(t *testing.T) {
	f, s := newFake(t)
	m := newMgr(t, s.URL)
	m.probe = func(*Entry) error { return errors.New("ziel spricht kein NetherNet-Signaling") }
	if _, err := m.Create(Request{IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false); err == nil {
		t.Fatal("Ziel ohne NetherNet haette abgelehnt werden muessen")
	}
	if len(m.entries) != 0 || f.server != nil {
		t.Fatal("abgelehntes Ziel darf nichts anlegen")
	}
}

func TestProbeTargetNeedsNetherNetAnswer(t *testing.T) {
	ok := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/join" {
			w.Write([]byte(`{"name":"x","protocol":2259}`))
			return
		}
		http.NotFound(w, r)
	}))
	defer ok.Close()
	web := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("<html>hallo</html>")) }))
	defer web.Close()
	redir := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, ok.URL+"/v1/join", 302) }))
	defer redir.Close()
	host := func(u string) string { return strings.TrimPrefix(u, "http://") }
	if err := probeTarget(&Entry{Dial: host(ok.URL), Scheme: "http"}); err != nil {
		t.Fatalf("NetherNet-Ziel abgelehnt: %v", err)
	}
	for name, u := range map[string]string{"normale Webseite": web.URL, "Weiterleitung": redir.URL} {
		if probeTarget(&Entry{Dial: host(u), Scheme: "http"}) == nil {
			t.Errorf("%s darf kein Ziel werden", name)
		}
	}
	badJSON := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write([]byte(`{"x":"protocol"}`)) }))
	defer badJSON.Close()
	if probeTarget(&Entry{Dial: host(badJSON.URL), Scheme: "http"}) == nil {
		t.Error("das Wort protocol ohne Zahlenfeld darf kein Ziel werden")
	}
	if probeTarget(&Entry{Dial: "127.0.0.1:1", Scheme: "http"}) == nil {
		t.Error("nicht erreichbares Ziel darf kein Ziel werden")
	}
}

func TestClientIPTrustsHeaderOnlyFromLoopback(t *testing.T) {
	mk := func(peer, hdr string) *http.Request {
		r := httptest.NewRequest("POST", "/bridge", nil)
		r.RemoteAddr = peer
		if hdr != "" {
			r.Header.Set("CF-Connecting-IP", hdr)
		}
		return r
	}
	if got := clientIP(mk("127.0.0.1:5", "203.0.113.9")); got != "203.0.113.9" {
		t.Fatalf("Header von Caddy ignoriert: %s", got)
	}
	if got := clientIP(mk("198.51.100.7:5", "203.0.113.9")); got != "198.51.100.7" {
		t.Fatalf("gefaelschter Header von aussen beachtet: %s", got)
	}
	if got := clientIP(mk("127.0.0.1:5", "kein-ip")); got != "127.0.0.1" {
		t.Fatalf("ungueltiger Header: %s", got)
	}
}

func TestHTTPSWithoutNameOnlyWhenAllowed(t *testing.T) {
	f, s := newFake(t)
	m := newMgr(t, s.URL)
	m.allowUnverified = true
	if _, err := m.Create(Request{IP: "8.8.8.8", Scheme: "https", Port: 19132, SignalingPort: 19132}, "c1", false); err != nil || !strings.Contains(string(f.server), "insecure_skip_verify") {
		t.Fatalf("err=%v json=%s", err, f.server)
	}
}

func TestRandomLabelIsAValidUniqueDNSLabel(t *testing.T) {
	seen := map[string]bool{}
	for range 200 {
		l := randomLabel()
		if !hostRe.MatchString(l) || len(l) > 63 || seen[l] {
			t.Fatalf("Label %q ungueltig oder doppelt", l)
		}
		seen[l] = true
	}
}

func TestIPv6IsCountedPerSlash64(t *testing.T) {
	mk := func(addr string) *http.Request {
		r := httptest.NewRequest("POST", "/bridge", nil)
		r.RemoteAddr = addr
		return r
	}
	a, b := clientIP(mk("[2001:db8:1:2::1]:5")), clientIP(mk("[2001:db8:1:2:ffff:1234:5678:9abc]:5"))
	if a != b || a != "2001:db8:1:2::/64" {
		t.Fatalf("gleiches /64 muss gleich zaehlen: %s %s", a, b)
	}
	if clientIP(mk("[2001:db8:1:3::1]:5")) == a {
		t.Fatal("anderes /64 muss getrennt zaehlen")
	}
	if clientIP(mk("198.51.100.7:5")) != "198.51.100.7" {
		t.Fatal("IPv4 unveraendert")
	}
}

func TestGlobalNewTargetCapAndIdleEviction(t *testing.T) {
	_, s := newFake(t)
	m := newMgr(t, s.URL)
	m.maxTargets = 2
	m.newGlobal = newLimiter(time.Hour, 4) // zaehlt auch die abgelehnte Anfrage
	mk := func(i int, client string) error {
		_, err := m.Create(Request{IP: netip.AddrFrom4([4]byte{8, 8, 8, byte(i)}).String(), Scheme: "http", Port: 19132, SignalingPort: 8080}, client, false)
		return err
	}
	if mk(1, "a") != nil || mk(2, "b") != nil {
		t.Fatal("erste Ziele muessen gehen")
	}
	if mk(3, "c") == nil {
		t.Fatal("volle Bruecke mit aktiven Zielen darf nichts Neues annehmen")
	}
	for _, e := range m.entries { // alle seit zwei Tagen ungenutzt
		e.LastUsed = time.Now().Add(-48 * time.Hour)
	}
	if err := mk(4, "d"); err != nil || len(m.entries) != 2 {
		t.Fatalf("ungenutztes Ziel haette verdraengt werden muessen: %v", err)
	}
	if mk(5, "e") == nil {
		t.Fatal("globale Obergrenze neuer Ziele pro Stunde nicht durchgesetzt")
	}
}

func TestMappedOwnAddressReachesTheTargetBehindTheTunnel(t *testing.T) {
	f, s := newFake(t)
	m := newMgr(t, s.URL)
	var err error
	if m.maps, err = parseMaps([]string{"203.0.113.99:19132=10.0.0.2:19132"}); err != nil { // 203.0.113.99 ist als eigene Adresse gesperrt
		t.Fatal(err)
	}
	var probed string
	m.probe = func(e *Entry) error { probed = e.Dial; return nil }
	r, err := m.Create(Request{IP: "203.0.113.99", Scheme: "http", Port: 19132, SignalingPort: 19132}, "c1", false)
	if err != nil || probed != "10.0.0.2:19132" || !strings.Contains(string(f.server), `"dial":"10.0.0.2:19132"`) {
		t.Fatalf("err=%v probed=%q resp=%+v json=%s", err, probed, r, f.server)
	}
	if _, err := m.Create(Request{IP: "203.0.113.99", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false); err == nil {
		t.Fatal("anderer Port der eigenen Adresse muss gesperrt bleiben")
	}
	if _, err := m.Create(Request{Host: "game.example", IP: "203.0.113.99", Scheme: "https", Port: 19132, SignalingPort: 19132}, "c1", false); err == nil {
		t.Fatal("https an der abgebildeten Adresse muss abgelehnt werden")
	}
	for _, bad := range []string{"203.0.113.99:19132", "x=10.0.0.2:19132", "203.0.113.99:19132=ohneport"} {
		if _, err := parseMaps([]string{bad}); err == nil {
			t.Errorf("%q haette abgelehnt werden muessen", bad)
		}
	}
}

func TestInternalCaddyErrorsDoNotReachTheCaller(t *testing.T) {
	bad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "geheime interne Konfiguration /config/apps/http/servers", 500)
	}))
	defer bad.Close()
	m := newMgr(t, bad.URL)
	_, err := m.Create(Request{IP: "8.8.8.8", Scheme: "http", Port: 19132, SignalingPort: 8080}, "c1", false)
	if err == nil || strings.Contains(err.Error(), "geheim") || strings.Contains(err.Error(), "caddy") {
		t.Fatalf("interner Fehler gelangt nach aussen: %v", err)
	}
}
