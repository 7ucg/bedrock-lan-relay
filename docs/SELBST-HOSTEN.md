# Selbst hosten: eigene Brücke und eigener Server für Konsolen

[English version](SELF-HOSTING.md)

Diese Anleitung zeigt, wie du (1) die App einrichtest, (2) deinen **eigenen kleinen Minecraft-Server** für Konsolen erreichbar machst und (3) eine **eigene Brücke** betreibst, statt die voreingestellte zu nutzen.

## Worum geht es?

Konsolen (PlayStation, Xbox, Switch) mit Bedrock 26.60 oder neuer suchen LAN-Spiele nur noch per NetherNet und verbinden sich nach dem Beitritt
**per HTTPS mit einem Hostnamen, dessen Zertifikat öffentlich vertraut ist**. Reine IPs und Server nur mit HTTP lehnt die Konsole ab.

- Hat dein Server **HTTPS mit Hostnamen** (Teil 2), verbindet sich die Konsole direkt. Du brauchst keine Brücke.
- Hat er das nicht, vermittelt eine **Brücke**: ein kleiner Dienst mit gültigem Zertifikat, der dem Server einen Namen unter seiner Domain gibt und nur die kleinen
  Anmelde-Nachrichten weiterreicht. **Das Spiel selbst läuft weiter direkt** zwischen Konsole und Server, nicht über die Brücke.

**Die App wird nur zum Beitreten gebraucht.** Sobald du über die LAN-Liste auf einem Server bist, läuft die Verbindung direkt zwischen Konsole und Server. Du bleibst
auch dann im Spiel, wenn du die App beendest, das Handy ausschaltest oder die Brücke ausfällt. Handy, App und Brücke werden erst wieder beim **nächsten Beitritt** gebraucht,
zum Beispiel nach dem Verlassen oder nach einem Verbindungsabbruch.

Die App nutzt standardmäßig eine öffentliche Brücke (kostenlos, ohne Konto). Sie erfährt die Serveradresse und den Zeitpunkt der Anfrage, sonst nichts.
Eine eigene Brücke (Teil 3) brauchst du nur, wenn du unabhängig sein willst.

## Teil 1: App einrichten

1. APK installieren (siehe README, Abschnitt „Build“) und starten. Die Konsolen-Funktion gibt es auf 64-Bit-ARM-Handys.
2. **Server hinzufügen:** Name (frei wählbar, erscheint in der LAN-Liste), Adresse und Port (Standard 19132).
   Besser ein **Hostname** (`play.beispiel.de`); eine reine **IP** funktioniert nur, wenn der Server HTTP-Signaling spricht, dann über die Brücke.
3. **Konsolen-Modus** einschalten (Standard) und **Starten** drücken.
4. Unter „Dauerbetrieb“ die Akku-Optimierung ausschalten und Benachrichtigungen erlauben.
5. Nach dem Beitritt kannst du die App schließen oder **Stoppen** drücken: Das Spiel läuft weiter. Die App brauchst du erst wieder, wenn du erneut beitreten willst.
6. Karte des Servers prüfen: „in der LAN-Liste sichtbar“ (direkt) oder „… Beitritt über deine Brücke“. „Keine NetherNet-Antwort“ heißt: Der Server spricht
   kein NetherNet-Signaling, ist nicht erreichbar oder braucht den Hostnamen statt der IP.
7. An der Konsole: Minecraft → Freunde → **LAN-Spiele**. Der Eintrag heißt **„Name aus der App · Servername“**. Handy und Konsole müssen im selben WLAN sein
   (kein Gast-WLAN mit Client-Isolation).
8. **Brücke ändern:** Karte „Brücke (optional)“. Adresse `https://bridge.deinedomain.de` eintragen und **Speichern** (Teil 3). Leer lassen schaltet die Brücke aus.

## Teil 2: Eigenen kleinen Server für Konsolen erreichbar machen (ohne Brücke)

Du brauchst: einen Server mit **Geyser** (2.12 oder neuer, eingebautes NetherNet-Signaling) oder dem Bedrock Dedicated Server (26.50+), eine **Domain** (oder Subdomain)
und ein **öffentlich vertrautes Zertifikat** dafür (zum Beispiel Let's Encrypt über Caddy).

1. Domain auf die öffentliche IP des Servers zeigen lassen (DNS-A-Eintrag, **nicht** hinter einem Proxy, der den Port nicht kennt).
2. Einen Reverse-Proxy (Caddy) vor das Signaling stellen: Er terminiert TLS auf dem Signaling-Port (TCP, Standard 19132) und leitet an Geyser weiter.
   Der Port muss von außen **per TCP** erreichbar sein, zusätzlich zu UDP 19132 für das Spiel.
3. In Geyser `signaling-trusted-proxies` auf die Adresse des Proxys setzen, und die öffentliche Adresse des Servers in `advertise-addresses` (Port des UDP-Spielverkehrs)
   eintragen, damit die Konsole die Medienverbindung findet. Die genauen Optionen stehen in der Geyser-Dokumentation
   ([Preparing for NetherNet](https://geysermc.org/crp/blog/preparing-for-nethernet)).
4. Prüfen: `curl -s https://play.beispiel.de:19132/v1/join` muss JSON mit dem Feld `"protocol"` liefern. Dann in der App den Hostnamen eintragen.

Hinweis: Ein Server nur mit HTTP-Signaling lässt sich über die Brücke erreichen, ohne dass du ein Zertifikat brauchst (Teil 3 oder die voreingestellte Brücke).

## Teil 3: Eigene Brücke betreiben

**Voraussetzungen:** ein kleiner Linux-Server (1 vCPU und 512 MB RAM reichen; Datenverkehr ist minimal) mit öffentlicher IP, eine **Domain bei Cloudflare** (Free-Plan genügt),
**Caddy 2** und Go 1.25 zum Bauen. Der Quelltext liegt in [`bridge/`](../bridge/).

1. **DNS bei Cloudflare:** Eintrag `*` (Typ A) auf die IP des Servers, **Proxy an** (orange Wolke). Das deckt `bridge.deinedomain.de` und alle Ziel-Namen ab.
   Bleibt die Wolke grau, steht die IP des Servers offen im DNS.
2. **Zertifikat:** Cloudflare → SSL/TLS → Modus **Full (strict)**; unter „Origin Server“ ein Origin-Zertifikat für `*.deinedomain.de` und `deinedomain.de` erzeugen.
   Als `/etc/caddy/certs/cf-origin-cert.pem` und `cf-origin-key.pem` speichern (Besitzer `caddy`, Schlüssel `chmod 600`).
3. **Bauen:**
   ```bash
   cd bridge && go test ./... && CGO_ENABLED=0 go build -o bridge-manager .
   ```
4. **Installieren** (als Root; legt Benutzer, Dienst, Caddy-Block und Firewall-Regeln an):
   ```bash
   sudo DOMAIN=deinedomain.de ./install.sh
   ```
   Die Brücke läuft als eigener Dienst ohne Root-Rechte und hört nur auf `127.0.0.1:8480`. Ziel-Namen liegen auf Port **8443** (einer der sechs HTTPS-Ports, die Cloudflare
   proxyt; mit `PORT=…` änderbar). Caddy braucht die Admin-Schnittstelle (Standard `localhost:2019`).
5. **Prüfen:**
   ```bash
   curl -s -X POST https://bridge.deinedomain.de/bridge -d '{}'                     # erwartet: 400
   curl -s -X POST https://bridge.deinedomain.de/bridge \
     -d '{"ip":"<IP eines Servers mit HTTP-Signaling>","scheme":"http","port":19132,"signalingPort":19132}'
   # Antwort {"host":"t-….deinedomain.de","port":8443}; dann:  curl -s https://t-….deinedomain.de:8443/v1/join
   ```
6. **In der App:** Karte „Brücke“ → `https://bridge.deinedomain.de` → Speichern.

**Was die Brücke tut und nicht tut**

- Jeder darf anonym ein Ziel anfragen; Begrenzung je Absender (30 Anfragen/Minute, 10 neue Ziele/Stunde, IPv6 je /64), höchstens 500 Ziele; ungenutzte Ziele werden nach 30 Tagen entfernt.
- Vor dem Anlegen prüft sie, ob das Ziel wirklich NetherNet-Signaling spricht (`GET /v1/join` mit JSON-Feld `protocol`). Private, lokale und eigene Adressen sind gesperrt.
  HTTPS-Ziele nur mit Hostnamen (Zertifikatsprüfung).
- Durchgelassen werden nur `GET /v1/join` und `POST /v1/join/<id>` (SDP, höchstens 1 MiB). Antworten fremder Server bekommen keine Cookies und eine abschottende Inhaltsrichtlinie.
- Port 8443 ist per Firewall nur für Cloudflare-Adressen offen; die API-Seite antwortet ohne Cloudflare mit 403.
- Eigene Server hinter einem Tunnel lassen sich mit `-map <öffentliche-ip>:19132=<interne-adresse>:19132` freigeben (nur HTTP, nur dieser Port).
- Die eigenen Adressen des Servers (Netzwerkschnittstellen) sind als Ziel gesperrt. Hängt die öffentliche IP **nicht** an einer Schnittstelle (NAT bei manchen Clouds wie AWS oder Oracle), gib sie an: `sudo DOMAIN=… DENY=<öffentliche-ip> ./install.sh`.
- Cookies und Anmeldedaten der Anfrage werden nicht an das Ziel weitergegeben. **Empfehlung:** Betreibe die Brücke auf einer **eigenen Domain**, auf der keine andere Seite Cookies setzt (nicht unter der Domain deiner Website), sonst teilt sie sich Cookie-Bereich und Vertrauen mit fremden Servern.
- **Es gibt keine Sperrliste.** Wer die Brücke öffentlich betreibt, sollte Missbrauchsmeldungen ernst nehmen und im Zweifel den Dienst oder einzelne Ziele
  (Eintrag aus `/var/lib/bridge-manager/state.json` löschen, Dienst neu starten) entfernen.

**Betrieb:** Logs mit `journalctl -u bridge-manager`; die Logs enthalten keine Zieladressen. Update: neues Binary bauen, nach `/opt/bridge-manager/bridge-manager` kopieren, `systemctl restart bridge-manager`.
Beim Start schreibt der Dienst die Caddy-Konfiguration neu; nach einem Caddy-Reload stellt er sie innerhalb einer Minute wieder her.

## Wenn es nicht klappt

- **Karte zeigt „keine NetherNet-Antwort“:** Server mit `curl -s http://host:19132/v1/join` (und `https://`) prüfen. Antwort muss JSON mit `protocol` sein.
- **Eintrag erscheint nicht in der LAN-Liste:** gleiches WLAN? Liste verlassen und neu öffnen; Relay in der App gestartet?
- **Konsole bricht nach dem Beitritt mit Fehler 115 ab:** Die Konsole bekam eine IP oder einen Namen ohne gültiges Zertifikat; Hostnamen verwenden oder die Brücke einschalten.
