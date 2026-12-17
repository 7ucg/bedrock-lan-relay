package main

import (
	"context"
	"net"
	"os"
)

// Android has no /etc/resolv.conf, so Go's resolver would ask [::1]:53. The app passes the active
// network's DNS server in NNP_DNS (host or host:port) and this makes the resolver use it.
func init() {
	dns := os.Getenv("NNP_DNS")
	if dns == "" {
		return
	}
	if _, _, err := net.SplitHostPort(dns); err != nil {
		dns = net.JoinHostPort(dns, "53")
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, dns)
		},
	}
}
