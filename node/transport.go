package hcnode

import (
	"context"
	"fmt"
	"net"
	"time"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/vless"
	"github.com/sagernet/sing/common/metadata"
)

const (
	tunnelServerPort  = 443
	tunnelDialTimeout = 15 * time.Second
)

// newTunnelDialer recreates the outbound used by hc-cli proxy-helper's
// ssh_tunnel.go: VLESS on server:443 with XTLS Vision over uTLS chrome and
// Reality, dialing destination:2022 through the tunnel. One dialer can open
// multiple connections; each is used for one SSH session.
func newTunnelDialer(ep *endpoint, baseCtx context.Context) (func() (net.Conn, error), error) {
	outbound, err := vless.NewOutbound(baseCtx, nil,
		log.NewNOPFactory().NewLogger(""), "", option.VLESSOutboundOptions{
			ServerOptions: option.ServerOptions{
				Server:     ep.Server,
				ServerPort: tunnelServerPort,
			},
			UUID: ep.UUID,
			Flow: "xtls-rprx-vision",
			OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{
				TLS: &option.OutboundTLSOptions{
					Enabled:    true,
					ServerName: ep.SNI,
					UTLS: &option.OutboundUTLSOptions{
						Enabled:     true,
						Fingerprint: "chrome",
					},
					Reality: &option.OutboundRealityOptions{
						Enabled:   true,
						PublicKey: ep.PBK,
						ShortID:   ep.SID,
					},
				},
			},
		})
	if err != nil {
		return nil, fmt.Errorf("create VLESS+Reality outbound: %w", err)
	}
	destination := metadata.ParseSocksaddr(ep.dialAddress())
	return func() (net.Conn, error) {
		ctx, cancel := context.WithTimeout(baseCtx, tunnelDialTimeout)
		defer cancel()
		conn, err := outbound.DialContext(ctx, "tcp", destination)
		if err != nil {
			return nil, fmt.Errorf("dial %s through VLESS+Reality tunnel: %w", destination, err)
		}
		return conn, nil
	}, nil
}
