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

	// proxyAllowedPeer is the only source address accepted on the SOCKS5
	// listener: the sandbox side of the WireGuard tunnel. `hc-proxy serve`
	// (the cli the sandbox protocol is built around) has no SOCKS5 username
	// or password support, so instead of leaving the listener open to every
	// address routed inside 10.8.0.0/16, connections from any other source
	// are closed and logged.
	proxyAllowedPeer = "10.8.255.1"

	// proxyStateLog is a Callback state for non-fatal, log-only events that
	// must not change the proxy's state in the UI (e.g. a rejected source).
	proxyStateLog = "log"
)

// Handshake probe timings; variables so tests can shorten them.
var (
	proxyHandshakeTimeout = 15 * time.Second
	proxyHandshakePoll    = 500 * time.Millisecond
	proxyHandshakeStale   = 4 * time.Minute
)

// ProxyConfig is the WireGuard egress proxy configuration: the same four
// fields `hc-proxy serve` reads from stdin
// ({endpoint, serverPublicKey, presharedKey, privateKey}).
type ProxyConfig struct {
	Endpoint        string `json:"endpoint"`        // Server WireGuard Endpoint, host:port
	ServerPublicKey string `json:"serverPublicKey"` // Sandbox WireGuard Public Key (base64)
	PresharedKey    string `json:"presharedKey"`    // optional WireGuard Preshared Key (base64)
	PrivateKey      string `json:"privateKey"`      // Client WireGuard Private Key (base64), from ProxyKeygen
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
// and relays every accepted connection through the phone's network. Only the
// sandbox WireGuard peer (10.8.255.1) is accepted as a SOCKS5 client.
//
// Status: "connecting" while the SOCKS5 listener is up but the WireGuard
// handshake has not completed, "connected" only after a handshake has been
// observed, "error" on timeout or when the handshake goes stale, and
// "disconnected" after StopProxy. Log-only notices use the state "log".
//
// Protocol errors (missing endpoint, malformed keys) are returned here;
// transport problems are reported through cb.OnStatus.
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
// safe to call repeatedly and when no proxy is running. Callers on Android
// run it off the main thread: it may wait for the serve goroutine (up to 20s
// in the worst case).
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

	rejectMu      sync.Mutex
	rejectCount   int
	lastRejectLog time.Time
}

func newProxyServer(config *ProxyConfig, cb Callback) (*proxyServer, error) {
	endpoint := strings.TrimSpace(config.Endpoint)
	if endpoint == "" {
		return nil, errors.New("endpoint is required")
	}
	if strings.ContainsAny(endpoint, "\r\n") {
		return nil, errors.New("endpoint must not contain newlines")
	}
	if err := validateProxyEndpoint(endpoint); err != nil {
		return nil, err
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
	if preshared := strings.TrimSpace(config.PresharedKey); preshared != "" {
		presharedHex, err := wireGuardKeyHex(preshared)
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

// validateProxyEndpoint checks that the WireGuard endpoint is a plain
// host:port. The endpoint is interpolated into the UAPI config string, so it
// must never carry whitespace or extra lines.
func validateProxyEndpoint(endpoint string) error {
	host, port, err := net.SplitHostPort(endpoint)
	if err != nil || host == "" {
		return errors.New("endpoint must be host:port")
	}
	n, err := strconv.Atoi(port)
	if err != nil || n < 1 || n > 65535 {
		return errors.New("endpoint port must be between 1 and 65535")
	}
	return nil
}

// proxySourceAllowed reports whether addr is the sandbox WireGuard peer
// (proxyAllowedPeer). Everything else routed into 10.8.0.0/16 is rejected.
func proxySourceAllowed(addr net.Addr) bool {
	if addr == nil {
		return false
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return false
	}
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	allow, err := netip.ParseAddr(proxyAllowedPeer)
	if err != nil {
		return false
	}
	return ip.Unmap() == allow.Unmap()
}

// peerFilteredListener closes every accepted connection whose remote address
// is not the sandbox WireGuard peer, so the SOCKS5 server only ever sees the
// one expected client.
type peerFilteredListener struct {
	net.Listener
	owner *proxyServer
}

func (l *peerFilteredListener) Accept() (net.Conn, error) {
	for {
		conn, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		if proxySourceAllowed(conn.RemoteAddr()) {
			return conn, nil
		}
		l.owner.logRejectedSource(conn.RemoteAddr())
		_ = conn.Close()
	}
}

// logRejectedSource records a rejected SOCKS5 client as a log-only callback
// event, throttled to at most one line every five seconds.
func (p *proxyServer) logRejectedSource(addr net.Addr) {
	now := time.Now()
	p.rejectMu.Lock()
	p.rejectCount++
	if !p.lastRejectLog.IsZero() && now.Sub(p.lastRejectLog) < 5*time.Second {
		p.rejectMu.Unlock()
		return
	}
	count := p.rejectCount
	p.rejectCount = 0
	p.lastRejectLog = now
	p.rejectMu.Unlock()

	source := "unknown"
	if addr != nil {
		source = addr.String()
	}
	p.status(proxyStateLog, fmt.Sprintf(
		"rejected SOCKS5 connection from %s (only the WireGuard peer %s is accepted); %d rejected since last report",
		source, proxyAllowedPeer, count,
	))
}

// lastHandshake reads the WireGuard peer handshake timestamp from the device
// UAPI state; ok is false until the first handshake has completed.
func (p *proxyServer) lastHandshake() (time.Time, bool) {
	raw, err := p.dev.IpcGet()
	if err != nil {
		return time.Time{}, false
	}
	for _, line := range strings.Split(raw, "\n") {
		value, found := strings.CutPrefix(line, "last_handshake_time_sec=")
		if !found {
			continue
		}
		sec, err := strconv.ParseInt(strings.TrimSpace(value), 10, 64)
		if err != nil || sec <= 0 {
			return time.Time{}, false
		}
		return time.Unix(sec, 0), true
	}
	return time.Time{}, false
}

// serve runs the SOCKS5 server until the proxy is stopped or the listener
// fails, while probing the WireGuard device so "connected" is only reported
// after a real handshake with the sandbox.
func (p *proxyServer) serve() {
	defer close(p.done)
	defer p.closeResources()

	listener := &peerFilteredListener{Listener: p.listener, owner: p}
	serveErr := make(chan error, 1)
	go func() { serveErr <- p.socks.Serve(listener) }()

	ticker := time.NewTicker(proxyHandshakePoll)
	defer ticker.Stop()
	handshakeDeadline := time.NewTimer(proxyHandshakeTimeout)
	defer handshakeDeadline.Stop()

	p.status(stateConnecting, "waiting for WireGuard handshake")
	connected := false

	for {
		select {
		case <-p.stop:
			return
		case err := <-serveErr:
			if err != nil {
				p.status(stateError, fmt.Sprintf("SOCKS5 server stopped: %v", err))
			} else {
				p.status(stateDisconnected, "SOCKS5 server stopped")
			}
			return
		case <-handshakeDeadline.C:
			if !connected {
				p.status(stateError,
					"WireGuard handshake timed out; check the endpoint, the keys and whether the sandbox has this client public key")
			}
		case <-ticker.C:
			last, ok := p.lastHandshake()
			fresh := ok && time.Since(last) < proxyHandshakeStale
			switch {
			case !connected && fresh:
				connected = true
				p.status(stateConnected, "WireGuard handshake ok; SOCKS5 proxy listening on "+
					net.JoinHostPort(proxyClientAddress, strconv.Itoa(proxyClientPort)))
			case connected && !fresh:
				connected = false
				p.status(stateError, "WireGuard handshake lost; waiting for the peer to reconnect")
			}
		}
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
	// Drop events from a proxy instance that has been replaced by a newer
	// one: a slow stop of the previous proxy must not clobber the current
	// state. Once proxyActive is cleared (StopProxy) the stopping instance is
	// still allowed to report "disconnected".
	proxyMu.Lock()
	superseded := proxyActive != nil && proxyActive != p
	proxyMu.Unlock()
	if superseded {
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
