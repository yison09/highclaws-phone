package hcnode

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/armon/go-socks5"
	"golang.org/x/crypto/curve25519"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

// WireGuard egress proxy constants, identical to highclaws-com/cli
// proxy-helper (main.go). The sandbox side routes 10.8.0.0/16 to this device,
// whose virtual address is 10.8.255.254; SOCKS5 is served on its port 1080
// and every connection it accepts leaves through the phone's own network.
const (
	proxyClientAddress = "10.8.255.254"
	proxyClientPort    = 1080
	proxyMTU           = 1420
	proxyKeepAlive     = 25
	proxyAllowedIP     = "10.8.0.0/16"
)

// ProxyConfig is the WireGuard egress proxy configuration: the same four
// fields `hc-proxy serve` reads from stdin
// ({endpoint, serverPublicKey, presharedKey, privateKey}).
type ProxyConfig struct {
	Endpoint        string // Server WireGuard Endpoint, host:port
	ServerPublicKey string // Sandbox WireGuard Public Key (base64)
	PresharedKey    string // optional WireGuard Preshared Key (base64)
	PrivateKey      string // Client WireGuard Private Key (base64), from ProxyKeygen
}

type proxyKeypair struct {
	PrivateKey string `json:"privateKey"`
	PublicKey  string `json:"publicKey"`
}

var (
	proxyMu     sync.Mutex
	proxyActive *proxyServer
)

// ProxyKeygen generates a WireGuard client keypair. The returned JSON is the
// same document `hc-proxy keygen` prints: {"privateKey":"…","publicKey":"…"}.
func ProxyKeygen() (string, error) {
	privateKey := make([]byte, curve25519.ScalarSize)
	if _, err := rand.Read(privateKey); err != nil {
		return "", fmt.Errorf("generate WireGuard private key: %w", err)
	}
	publicKey, err := curve25519.X25519(privateKey, curve25519.Basepoint)
	if err != nil {
		return "", fmt.Errorf("derive WireGuard public key: %w", err)
	}
	data, err := json.Marshal(proxyKeypair{
		PrivateKey: base64.StdEncoding.EncodeToString(privateKey),
		PublicKey:  base64.StdEncoding.EncodeToString(publicKey),
	})
	if err != nil {
		return "", fmt.Errorf("encode WireGuard keypair: %w", err)
	}
	return string(data), nil
}

// StartProxy validates the config, stops any previous proxy and runs the
// WireGuard egress proxy in the background. It is the phone equivalent of
// `hc-proxy serve`: a WireGuard device on a netstack TUN brings up the tunnel
// to the sandbox, then a SOCKS5 server listens on 10.8.255.254:1080 inside it
// and relays every accepted connection through the phone's network.
//
// Protocol errors (missing endpoint, malformed keys) are returned here;
// transport problems are reported through cb.OnStatus("error", …).
func StartProxy(config *ProxyConfig, cb Callback) error {
	if config == nil {
		return errors.New("proxy config is nil")
	}
	p, err := newProxyServer(config, cb)
	if err != nil {
		return err
	}

	proxyMu.Lock()
	previous := proxyActive
	proxyActive = p
	proxyMu.Unlock()

	// A repeated Start replaces the previous proxy.
	if previous != nil {
		previous.stopNow()
	}
	go p.serve()
	return nil
}

// StopProxy stops the WireGuard egress proxy and closes the tunnel. It is
// safe to call repeatedly and when no proxy is running.
func StopProxy() {
	proxyMu.Lock()
	p := proxyActive
	proxyActive = nil
	proxyMu.Unlock()
	if p != nil {
		p.stopNow()
	}
}

type proxyServer struct {
	cb Callback

	dev      *device.Device
	listener net.Listener
	socks    *socks5.Server
	// network is the clientside netstack; tests dial the SOCKS5 listener
	// through it.
	network *netstack.Net

	stopOnce   sync.Once
	closeOnce  sync.Once
	notifyOnce sync.Once
	stop       chan struct{}
	done       chan struct{}
}

func newProxyServer(config *ProxyConfig, cb Callback) (*proxyServer, error) {
	endpoint := strings.TrimSpace(config.Endpoint)
	if endpoint == "" {
		return nil, errors.New("endpoint is required")
	}
	privateHex, err := wireGuardKeyHex(config.PrivateKey)
	if err != nil {
		return nil, fmt.Errorf("invalid private key: %w", err)
	}
	peerHex, err := wireGuardKeyHex(config.ServerPublicKey)
	if err != nil {
		return nil, fmt.Errorf("invalid sandbox public key: %w", err)
	}
	wgConfig := fmt.Sprintf(
		"private_key=%s\nreplace_peers=true\npublic_key=%s\nendpoint=%s\n"+
			"persistent_keepalive_interval=%d\nallowed_ip=%s\n",
		privateHex,
		peerHex,
		endpoint,
		proxyKeepAlive,
		proxyAllowedIP,
	)
	if config.PresharedKey != "" {
		presharedHex, err := wireGuardKeyHex(config.PresharedKey)
		if err != nil {
			return nil, fmt.Errorf("invalid preshared key: %w", err)
		}
		wgConfig += fmt.Sprintf("preshared_key=%s\n", presharedHex)
	}

	tunDevice, network, err := netstack.CreateNetTUN(
		[]netip.Addr{netip.MustParseAddr(proxyClientAddress)},
		nil,
		proxyMTU,
	)
	if err != nil {
		return nil, fmt.Errorf("create WireGuard netstack device: %w", err)
	}
	dev := device.NewDevice(
		tunDevice,
		conn.NewDefaultBind(),
		device.NewLogger(device.LogLevelError, "wireguard: "),
	)
	if err := dev.IpcSet(wgConfig); err != nil {
		dev.Close()
		return nil, fmt.Errorf("configure WireGuard: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("start WireGuard: %w", err)
	}

	listener, err := network.ListenTCP(&net.TCPAddr{
		IP:   net.ParseIP(proxyClientAddress),
		Port: proxyClientPort,
	})
	if err != nil {
		dev.Close()
		return nil, fmt.Errorf("listen on virtual SOCKS address: %w", err)
	}
	socks, err := socks5.New(&socks5.Config{})
	if err != nil {
		_ = listener.Close()
		dev.Close()
		return nil, fmt.Errorf("create SOCKS5 server: %w", err)
	}
	return &proxyServer{
		cb:       cb,
		dev:      dev,
		listener: listener,
		socks:    socks,
		network:  network,
		stop:     make(chan struct{}),
		done:     make(chan struct{}),
	}, nil
}

// serve runs the SOCKS5 server until the proxy is stopped or the listener
// fails, then releases the WireGuard device.
func (p *proxyServer) serve() {
	defer close(p.done)
	defer p.closeResources()

	p.status(stateConnected, "SOCKS5 proxy listening on "+net.JoinHostPort(
		proxyClientAddress, strconv.Itoa(proxyClientPort),
	))
	err := p.socks.Serve(p.listener)
	select {
	case <-p.stop:
		return
	default:
	}
	if err != nil {
		p.status(stateError, fmt.Sprintf("SOCKS5 server stopped: %v", err))
	} else {
		p.status(stateDisconnected, "SOCKS5 server stopped")
	}
}

func (p *proxyServer) closeResources() {
	p.closeOnce.Do(func() {
		_ = p.listener.Close()
		p.dev.Close()
	})
}

func (p *proxyServer) stopNow() {
	p.stopOnce.Do(func() {
		close(p.stop)
		p.closeResources()
	})
	select {
	case <-p.done:
	case <-time.After(20 * time.Second):
	}
	p.notifyOnce.Do(func() {
		p.notify(stateDisconnected, "stopped")
	})
}

func (p *proxyServer) status(state, detail string) {
	select {
	case <-p.stop:
		return
	default:
	}
	p.notify(state, detail)
}

func (p *proxyServer) notify(state, detail string) {
	if p.cb == nil {
		return
	}
	// A Kotlin callback must never take down the serving goroutine.
	defer func() {
		_ = recover()
	}()
	p.cb.OnStatus(state, detail)
}

// wireGuardKeyHex validates a base64 WireGuard key (32 bytes) and returns it
// as the lowercase hex string wireguard-go's IpcSet expects.
func wireGuardKeyHex(value string) (string, error) {
	decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(value))
	if err != nil {
		return "", err
	}
	if len(decoded) != curve25519.ScalarSize {
		return "", fmt.Errorf("key must decode to %d bytes", curve25519.ScalarSize)
	}
	return hex.EncodeToString(decoded), nil
}
