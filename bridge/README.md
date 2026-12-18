# bridge

The bridge manager: a small Go service that gives a NetherNet server a name with a valid certificate (`<label>.<your domain>`), so consoles can join it.
It only relays the sign-in messages (`GET /v1/join`, `POST /v1/join/<id>`); the game itself runs directly between console and server.

- Setup and operation: [../docs/SELF-HOSTING.md](../docs/SELF-HOSTING.md) ([Deutsch](../docs/SELBST-HOSTEN.md))
- Build and test: `go test ./... && CGO_ENABLED=0 go build -o bridge-manager .` (Go 1.25+, no dependencies)
- Install on a server: `sudo DOMAIN=example.com ./install.sh`
- API: `POST /bridge` with `{"host"|"ip", "scheme", "port", "signalingPort"}` returns `{"host","port"}`; run `./bridge-manager -h` for all options.
