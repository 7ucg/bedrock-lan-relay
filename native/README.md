# native/

Baut das mitgelieferte Programm `libnnproxy.so` (Konsolen-Modus): [NetherNetProxy](https://github.com/FlowLabsWorks/NetherNetProxy)
von FlowLabsWorks (MIT, Lizenz in `LICENSE.NetherNetProxy`).

- `build.sh` klont genau den gepinnten Commit (volle SHA, wird nach dem Checkout geprueft), kopiert `dns_override.go` hinein,
  wendet `local-ips.patch` und `bridge-transfer.patch` an und baut mit `CGO_ENABLED=0 GOOS=android GOARCH=arm64`. Go-Module werden ueber deren `go.sum` geprueft.
- Gelesen wurde der Quelltext (rund 4900 Zeilen): ein HTTP-Abruf der Serverinfos (`/v1/join`), LAN-Discovery auf UDP 7551,
  DTLS/SCTP ueber pion; keine Prozessstarts, keine Dateizugriffe ausser der Konfiguration. Beim Wechsel des Commits den
  Quelltext erneut pruefen.
- `dns_override.go`: DNS-Server aus `NNP_DNS`, weil Android keine `resolv.conf` hat.
- `local-ips.patch`: lokale Adressen aus `NNP_LOCAL_IPS`, weil Android Apps das Auflisten der Netzwerkschnittstellen (Netlink) verbietet.
- `bridge-transfer.patch`: optionale Felder `transfer_host` und `transfer_port` je Welt. Die Server-Info kommt vom echten Server, die Konsole wird zu einer Bruecke (mit gueltigem Zertifikat) uebergeben. Enthaelt einen Test.
