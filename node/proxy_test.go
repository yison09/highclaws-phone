package hcnode

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/curve25519"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

type statusEvent struct {
	state  string
	detail string
}

// statusLog records Callback.OnStatus calls so tests can wait for a state.
type statusLog struct {
	mu     sync.Mutex
	events []statusEvent
	ch     chan statusEvent
}

func newStatusLog() *statusLog {
	return &statusLog{ch: make(chan statusEvent, 32)}
}

func (l *statusLog) OnStatus(state, detail string) {
	event := statusEvent{state: state, detail: detail}
	l.mu.Lock()
	l.events = append(l.events, event)
	l.mu.Unlock()
	select {
	case l.ch <- event:
	default:
	}
}

// wait blocks until the given state is reported and returns its detail.
func (l *statusLog) wait(t *testing.T, want string, timeout time.Duration) string {
	t.Helper()
	deadline := time.After(timeout)
	for {
		select {
		case event := <-l.ch:
			if event.state == want {
				return event.detail
			}
		case <-deadline:
			l.mu.Lock()
			seen := append([]statusEvent(nil), l.events...)
			l.mu.Unlock()
			t.Fatalf("timed out waiting for status %q; saw %v", want, seen)
			return ""
		}
	}
}

// snapshot returns the status events seen so far.
func (l *statusLog) snapshot() []statusEvent {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]statusEvent(nil), l.events...)
}

// has reports whether a state has been reported already.
func (l *statusLog) has(state string) bool {
	for _, event := range l.snapshot() {
		if event.state == state {
			return true
		}
	}
	return false
}

type testKeypair struct {
	PrivateKey string
	PublicKey  string
}

func mustProxyKeypair(t *testing.T) testKeypair {
	t.Helper()
	raw, err := ProxyKeygen()
	if err != nil {
		t.Fatalf("ProxyKeygen: %v", err)
	}
	var kp testKeypair
	if err := json.Unmarshal([]byte(raw), &kp); err != nil {
		t.Fatalf("ProxyKeygen returned invalid JSON %q: %v", raw, err)
	}
	return kp
}

func TestProxyKeygen(t *testing.T) {
	raw, err := ProxyKeygen()
	if err != nil {
		t.Fatalf("ProxyKeygen: %v", err)
	}
	// Same JSON document `hc-proxy keygen` prints.
	var fields map[string]string
	if err := json.Unmarshal([]byte(raw), &fields); err != nil {
		t.Fatalf("unmarshal %q: %v", raw, err)
	}
	if len(fields) != 2 || fields["privateKey"] == "" || fields["publicKey"] == "" {
		t.Fatalf("unexpected keygen output %q", raw)
	}
	privateKey, err := base64.StdEncoding.DecodeString(fields["privateKey"])
	if err != nil || len(privateKey) != curve25519.ScalarSize {
		t.Fatalf("privateKey is not base64 of %d bytes: %v", curve25519.ScalarSize, err)
	}
	publicKey, err := base64.StdEncoding.DecodeString(fields["publicKey"])
	if err != nil || len(publicKey) != curve25519.ScalarSize {
		t.Fatalf("publicKey is not base64 of %d bytes: %v", curve25519.ScalarSize, err)
	}
	derived, err := curve25519.X25519(privateKey, curve25519.Basepoint)
	if err != nil {
		t.Fatalf("derive public key: %v", err)
	}
	if !bytes.Equal(derived, publicKey) {
		t.Fatalf("publicKey is not X25519(privateKey, basepoint)")
	}
	if again := mustProxyKeypair(t); again.PrivateKey == fields["privateKey"] {
		t.Fatalf("ProxyKeygen returned the same key twice")
	}
}

func TestStartProxyValidation(t *testing.T) {
	keys := mustProxyKeypair(t)
	shortKey := base64.StdEncoding.EncodeToString(make([]byte, 16))
	cases := []struct {
		name string
		cfg  *ProxyConfig
		want string
	}{
		{"nil config", nil, "proxy config is nil"},
		{
			"empty endpoint",
			&ProxyConfig{ServerPublicKey: keys.PublicKey, PrivateKey: keys.PrivateKey},
			"endpoint is required",
		},
		{
			"invalid private key",
			&ProxyConfig{Endpoint: "127.0.0.1:1", ServerPublicKey: keys.PublicKey, PrivateKey: "not base64!"},
			"invalid private key",
		},
		{
			"short private key",
			&ProxyConfig{Endpoint: "127.0.0.1:1", ServerPublicKey: keys.PublicKey, PrivateKey: shortKey},
			"invalid private key",
		},
		{
			"invalid server key",
			&ProxyConfig{Endpoint: "127.0.0.1:1", ServerPublicKey: shortKey, PrivateKey: keys.PrivateKey},
			"invalid sandbox public key",
		},
		{
			"invalid preshared key",
			&ProxyConfig{
				Endpoint:        "127.0.0.1:1",
				ServerPublicKey: keys.PublicKey,
				PrivateKey:      keys.PrivateKey,
				PresharedKey:    shortKey,
			},
			"invalid preshared key",
		},
		{
			"endpoint without port",
			&ProxyConfig{Endpoint: "127.0.0.1", ServerPublicKey: keys.PublicKey, PrivateKey: keys.PrivateKey},
			"endpoint must be host:port",
		},
		{
			"endpoint with newline",
			&ProxyConfig{
				Endpoint:        "127.0.0.1:1\nallowed_ip=0.0.0.0/0",
				ServerPublicKey: keys.PublicKey,
				PrivateKey:      keys.PrivateKey,
			},
			"endpoint must not contain newlines",
		},
		{
			"endpoint port out of range",
			&ProxyConfig{Endpoint: "127.0.0.1:0", ServerPublicKey: keys.PublicKey, PrivateKey: keys.PrivateKey},
			"endpoint port must be between 1 and 65535",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := StartProxy(tc.cfg, nil)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("StartProxy error = %v, want containing %q", err, tc.want)
			}
		})
	}
	if p := activeProxy(); p != nil {
		t.Fatalf("a failed StartProxy left a proxy running")
	}
}

func TestProxyLifecycle(t *testing.T) {
	t.Cleanup(StopProxy)
	oldTimeout, oldPoll := proxyHandshakeTimeout, proxyHandshakePoll
	proxyHandshakeTimeout = 400 * time.Millisecond
	proxyHandshakePoll = 20 * time.Millisecond
	t.Cleanup(func() {
		proxyHandshakeTimeout = oldTimeout
		proxyHandshakePoll = oldPoll
	})
	keys := mustProxyKeypair(t)
	cfg := &ProxyConfig{
		Endpoint:        "127.0.0.1:1",
		ServerPublicKey: keys.PublicKey,
		PrivateKey:      keys.PrivateKey,
	}

	first := newStatusLog()
	if err := StartProxy(cfg, first); err != nil {
		t.Fatalf("StartProxy: %v", err)
	}
	// The listener is up immediately, but "connected" waits for a real
	// WireGuard handshake. With no reachable peer the probe must time out
	// and report an explicit error instead of claiming success.
	first.wait(t, stateConnecting, 2*time.Second)
	detail := first.wait(t, stateError, 3*time.Second)
	if !strings.Contains(detail, "handshake timed out") {
		t.Fatalf("timeout detail = %q, want handshake timeout hint", detail)
	}

	// A repeated Start replaces the previous proxy.
	second := newStatusLog()
	if err := StartProxy(cfg, second); err != nil {
		t.Fatalf("second StartProxy: %v", err)
	}
	// The replaced instance must not report anything to its old callback;
	// only the new instance emits status now.
	second.wait(t, stateConnecting, 2*time.Second)

	StopProxy()
	second.wait(t, stateDisconnected, 5*time.Second)
	if p := activeProxy(); p != nil {
		t.Fatalf("StopProxy left an active proxy")
	}
	// StopProxy is safe to call repeatedly.
	StopProxy()
}

func TestStartProxyWhitespacePresharedKey(t *testing.T) {
	t.Cleanup(StopProxy)
	oldTimeout, oldPoll := proxyHandshakeTimeout, proxyHandshakePoll
	proxyHandshakeTimeout = 50 * time.Millisecond
	proxyHandshakePoll = 10 * time.Millisecond
	t.Cleanup(func() {
		proxyHandshakeTimeout = oldTimeout
		proxyHandshakePoll = oldPoll
	})
	keys := mustProxyKeypair(t)
	err := StartProxy(&ProxyConfig{
		Endpoint:        "127.0.0.1:1",
		ServerPublicKey: keys.PublicKey,
		PrivateKey:      keys.PrivateKey,
		PresharedKey:    "   ",
	}, nil)
	if err != nil {
		t.Fatalf("whitespace preshared key should be treated as absent: %v", err)
	}
}

func TestProxySourceAllowed(t *testing.T) {
	cases := []struct {
		addr string
		want bool
	}{
		{"10.8.255.1:41000", true},
		{"10.8.255.9:41000", false},
		{"10.8.255.254:41000", false},
		{"10.8.0.1:1080", false},
		{"192.168.1.5:1234", false},
		{"not-an-address", false},
		{"", false},
	}
	for _, tc := range cases {
		var addr net.Addr
		if tc.addr != "" {
			addr = testAddr(tc.addr)
		}
		if got := proxySourceAllowed(addr); got != tc.want {
			t.Errorf("proxySourceAllowed(%q) = %v, want %v", tc.addr, got, tc.want)
		}
	}
}

type testAddr string

func (a testAddr) Network() string { return "tcp" }
func (a testAddr) String() string  { return string(a) }

func TestProxySOCKS5ThroughWireGuard(t *testing.T) {
	for _, withPSK := range []bool{false, true} {
		name := "no preshared key"
		if withPSK {
			name = "with preshared key"
		}
		t.Run(name, func(t *testing.T) {
			runProxyE2E(t, withPSK)
		})
	}
}

// runProxyE2E drives the whole data path: a peer WireGuard device standing in
// for the sandbox dials the client's SOCKS5 listener on 10.8.255.254:1080
// through the tunnel, asks it to connect to a host echo server, and checks
// the bytes come back.
func runProxyE2E(t *testing.T, withPSK bool) {
	t.Cleanup(StopProxy)
	echoPort := startEchoServer(t)

	clientKeys := mustProxyKeypair(t)
	clientPublicKey, err := base64.StdEncoding.DecodeString(clientKeys.PublicKey)
	if err != nil {
		t.Fatalf("decode client public key: %v", err)
	}

	var preshared []byte
	if withPSK {
		preshared = make([]byte, curve25519.ScalarSize)
		if _, err := rand.Read(preshared); err != nil {
			t.Fatalf("generate preshared key: %v", err)
		}
	}

	server := startTestWGServer(t, clientPublicKey, preshared)

	var presharedB64 string
	if withPSK {
		presharedB64 = base64.StdEncoding.EncodeToString(preshared)
	}
	status := newStatusLog()
	if err := StartProxy(&ProxyConfig{
		Endpoint:        fmt.Sprintf("127.0.0.1:%d", server.port),
		ServerPublicKey: base64.StdEncoding.EncodeToString(server.pub),
		PresharedKey:    presharedB64,
		PrivateKey:      clientKeys.PrivateKey,
	}, status); err != nil {
		t.Fatalf("StartProxy: %v", err)
	}
	status.wait(t, stateConnecting, 5*time.Second)

	proxy := activeProxy()
	if proxy == nil {
		t.Fatalf("no active proxy after StartProxy")
	}
	// Now that the client has bound its WireGuard UDP socket, tell the peer
	// device where it is so it can start the handshake.
	clientPort := udpListenPort(t, proxy.dev)
	peerUpdate := fmt.Sprintf(
		"public_key=%s\nupdate_only=true\nendpoint=127.0.0.1:%d\n",
		hex.EncodeToString(clientPublicKey), clientPort,
	)
	if err := server.dev.IpcSet(peerUpdate); err != nil {
		t.Fatalf("set peer endpoint: %v", err)
	}

	// Nothing has touched the tunnel yet, so no handshake can have happened.
	if status.has(stateConnected) {
		t.Fatalf("reported %q before any handshake: %v", stateConnected, status.snapshot())
	}

	// Kick the WireGuard handshake off with a one-byte UDP datagram before the
	// TCP dial. Dialing TCP as the very first packet through a tunnel that has
	// not handshaken yet occasionally lost the SYN and hung until the dial
	// deadline (seen on GitHub runners); with an established session the TCP
	// connect is reliable.
	udp, err := server.net.DialUDPAddrPort(
		netip.AddrPortFrom(netip.MustParseAddr("10.8.255.1"), 0),
		netip.MustParseAddrPort("10.8.255.254:1080"),
	)
	if err != nil {
		t.Logf("trigger handshake with UDP: %v", err)
	} else {
		_, _ = udp.Write([]byte{0})
		_ = udp.Close()
	}

	// "connected" must only be reported now that a handshake has completed,
	// not when the listener was created.
	status.wait(t, stateConnected, 15*time.Second)

	conn, err := dialThroughWireGuard(server.net, "tcp", "10.8.255.254:1080", 15*time.Second)
	if err != nil {
		t.Logf("server WireGuard state:\n%s", ipcDump(server.dev))
		t.Logf("client WireGuard state:\n%s", ipcDump(proxy.dev))
		t.Logf("proxy status events: %v", status.snapshot())
		t.Fatalf("dial SOCKS5 listener through WireGuard: %v", err)
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(15 * time.Second)); err != nil {
		t.Fatalf("set deadline: %v", err)
	}

	socks5Connect(t, conn, "127.0.0.1", echoPort)
	payload := "ping through hc-proxy"
	if _, err := conn.Write([]byte(payload)); err != nil {
		t.Fatalf("write payload: %v", err)
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(conn, got); err != nil {
		t.Fatalf("read echo: %v", err)
	}
	if string(got) != payload {
		t.Fatalf("echo = %q, want %q", got, payload)
	}
}

// dialThroughWireGuard dials addr through a netstack WireGuard device. Each
// attempt has its own short timeout and the whole call is retried until
// overall times out: the first TCP segment through a freshly handshaken tunnel
// can still occasionally be dropped on slow CI runners, which hung the old
// single dial for its full 15s deadline.
func dialThroughWireGuard(network *netstack.Net, networkName, addr string, timeout time.Duration) (net.Conn, error) {
	deadline := time.Now().Add(timeout)
	var lastErr error
	for attempt := 1; ; attempt++ {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		conn, err := network.DialContext(ctx, networkName, addr)
		cancel()
		if err == nil {
			return conn, nil
		}
		lastErr = err
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("after %d attempts: %w", attempt, lastErr)
		}
		time.Sleep(500 * time.Millisecond)
	}
}

// ipcDump returns the WireGuard device state without private key material.
func ipcDump(dev *device.Device) string {
	raw, err := dev.IpcGet()
	if err != nil {
		return "IpcGet error: " + err.Error()
	}
	var b strings.Builder
	for _, line := range strings.Split(raw, "\n") {
		if strings.HasPrefix(line, "private_key=") || strings.HasPrefix(line, "preshared_key=") {
			continue
		}
		b.WriteString(line)
		b.WriteString("\n")
	}
	return b.String()
}

func activeProxy() *proxyServer {
	proxyMu.Lock()
	defer proxyMu.Unlock()
	return proxyActive
}

func udpListenPort(t *testing.T, dev *device.Device) int {
	t.Helper()
	config, err := dev.IpcGet()
	if err != nil {
		t.Fatalf("IpcGet: %v", err)
	}
	for _, line := range strings.Split(config, "\n") {
		value, ok := strings.CutPrefix(line, "listen_port=")
		if !ok {
			continue
		}
		port, err := strconv.Atoi(value)
		if err != nil {
			t.Fatalf("parse listen_port %q: %v", value, err)
		}
		if port == 0 {
			t.Fatalf("WireGuard device has no UDP port")
		}
		return port
	}
	t.Fatalf("IpcGet output has no listen_port:\n%s", config)
	return 0
}

type testWGServer struct {
	dev  *device.Device
	net  *netstack.Net
	port int
	pub  []byte // WireGuard public key matching dev's private key
}

// startTestWGServer brings up a WireGuard device with a netstack TUN acting
// as the sandbox side: its address is 10.8.255.1 and it accepts the client's
// public key as a peer allowed to use 10.8.255.254.
func startTestWGServer(t *testing.T, clientPublicKey, preshared []byte) *testWGServer {
	t.Helper()
	privateKey := make([]byte, curve25519.ScalarSize)
	if _, err := rand.Read(privateKey); err != nil {
		t.Fatalf("generate server private key: %v", err)
	}
	publicKey, err := curve25519.X25519(privateKey, curve25519.Basepoint)
	if err != nil {
		t.Fatalf("derive server public key: %v", err)
	}
	tun, network, err := netstack.CreateNetTUN(
		[]netip.Addr{netip.MustParseAddr("10.8.255.1")},
		nil,
		proxyMTU,
	)
	if err != nil {
		t.Fatalf("create server netstack TUN: %v", err)
	}
	dev := device.NewDevice(
		tun,
		conn.NewDefaultBind(),
		device.NewLogger(device.LogLevelError, "wg-test-server: "),
	)
	t.Cleanup(dev.Close)

	config := fmt.Sprintf(
		"private_key=%s\nlisten_port=0\nreplace_peers=true\npublic_key=%s\nallowed_ip=10.8.255.254/32\n",
		hex.EncodeToString(privateKey), hex.EncodeToString(clientPublicKey),
	)
	if len(preshared) > 0 {
		config += "preshared_key=" + hex.EncodeToString(preshared) + "\n"
	}
	if err := dev.IpcSet(config); err != nil {
		t.Fatalf("configure server WireGuard: %v", err)
	}
	if err := dev.Up(); err != nil {
		t.Fatalf("start server WireGuard: %v", err)
	}
	return &testWGServer{dev: dev, net: network, port: udpListenPort(t, dev), pub: publicKey}
}

// startEchoServer runs a host TCP echo server (the "internet" destination the
// SOCKS5 server will dial) and returns its port.
func startEchoServer(t *testing.T) int {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen echo server: %v", err)
	}
	t.Cleanup(func() {
		_ = listener.Close()
	})
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(conn)
		}
	}()
	return listener.Addr().(*net.TCPAddr).Port
}

// socks5Connect performs an unauthenticated SOCKS5 CONNECT (IPv4) to
// host:port on conn.
func socks5Connect(t *testing.T, conn net.Conn, host string, port int) {
	t.Helper()
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		t.Fatalf("write SOCKS5 greeting: %v", err)
	}
	greeting := make([]byte, 2)
	if _, err := io.ReadFull(conn, greeting); err != nil {
		t.Fatalf("read SOCKS5 greeting: %v", err)
	}
	if greeting[0] != 5 || greeting[1] != 0 {
		t.Fatalf("SOCKS5 greeting reply = %v, want [5 0]", greeting)
	}
	ip := net.ParseIP(host).To4()
	if ip == nil {
		t.Fatalf("test helper needs an IPv4 literal, got %q", host)
	}
	request := []byte{
		5, 1, 0, 1,
		ip[0], ip[1], ip[2], ip[3],
		byte(port >> 8), byte(port),
	}
	if _, err := conn.Write(request); err != nil {
		t.Fatalf("write SOCKS5 connect: %v", err)
	}
	reply := make([]byte, 10)
	if _, err := io.ReadFull(conn, reply); err != nil {
		t.Fatalf("read SOCKS5 connect reply: %v", err)
	}
	if reply[0] != 5 || reply[1] != 0 {
		t.Fatalf("SOCKS5 connect reply = %v, want status 0", reply)
	}
}
