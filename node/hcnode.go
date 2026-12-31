// Package hcnode exposes the HighClaws Safe Connect device node to Kotlin via
// gomobile bind. It connects to the sandbox over a VLESS+Reality tunnel,
// requests a reverse TCP forward, and answers sandbox SSH exec/shell requests
// through an Executor implemented on the Kotlin side.
package hcnode

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/ssh"
)

// ExecResult is the outcome of one command run by an Executor.
type ExecResult struct {
	Stdout   []byte
	Stderr   string
	ExitCode int
}

// Executor runs a command received from the sandbox over SSH.
type Executor interface {
	Exec(cmd string) *ExecResult
}

// Callback receives connection state changes. state is one of "connecting",
// "connected", "disconnected" or "error"; detail carries a reason or hint.
type Callback interface {
	OnStatus(state string, detail string)
}

// Config holds the endpoint and the credentials for the in-process SSH server.
type Config struct {
	Endpoint  string // base64url JSON: {server,destination,uuid,pbk,sid,sni,key,host_key,port}
	Password  string // password the sandbox uses to log in to the phone
	PublicKey string // optional OpenSSH authorized_keys line; empty disables key auth
}

const (
	stateConnecting   = "connecting"
	stateConnected    = "connected"
	stateDisconnected = "disconnected"
	stateError        = "error"

	buildVersion = "0.4.0"

	maxRetryWait        = 10 * time.Minute
	sshHandshakeTimeout = 20 * time.Second
	keepAliveInterval   = 30 * time.Second
	keepAliveTimeout    = 20 * time.Second
)

var (
	activeMu sync.Mutex
	active   *node
)

// Version returns the node implementation version.
func Version() string {
	return buildVersion
}

// Start validates the config, stops any previous run and launches the tunnel
// in the background. Transport failures are reported through cb.OnStatus.
func Start(config *Config, executor Executor, cb Callback) error {
	if config == nil {
		return errors.New("config is nil")
	}
	if executor == nil {
		return errors.New("executor is nil")
	}
	ep, err := parseEndpoint(config.Endpoint)
	if err != nil {
		return err
	}
	signer, err := ssh.ParsePrivateKey([]byte(ep.Key))
	if err != nil {
		return fmt.Errorf("endpoint key is not a valid SSH private key: %w", err)
	}
	hostKey, _, _, _, err := ssh.ParseAuthorizedKey([]byte(strings.TrimSpace(ep.HostKey)))
	if err != nil {
		return fmt.Errorf("endpoint host_key is not a valid SSH public key: %w", err)
	}
	server, err := newSSHServer(config.Password, config.PublicKey, executor)
	if err != nil {
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	n := &node{
		endpoint: ep,
		signer:   signer,
		hostKey:  hostKey,
		server:   server,
		cb:       cb,
		ctx:      ctx,
		cancel:   cancel,
		stop:     make(chan struct{}),
		done:     make(chan struct{}),
	}

	activeMu.Lock()
	previous := active
	active = n
	activeMu.Unlock()

	// A repeated Start replaces the previous connection.
	if previous != nil {
		previous.stopNow()
	}
	go n.run()
	return nil
}

// Stop disconnects the current node and cancels all reconnects. It is safe to
// call repeatedly and when no node is running.
func Stop() {
	activeMu.Lock()
	n := active
	active = nil
	activeMu.Unlock()
	if n != nil {
		n.stopNow()
	}
}

type node struct {
	endpoint *endpoint
	signer   ssh.Signer
	hostKey  ssh.PublicKey
	server   *sshServer
	cb       Callback

	ctx    context.Context
	cancel context.CancelFunc
	stop   chan struct{}
	done   chan struct{}

	stopOnce   sync.Once
	notifyOnce sync.Once

	mu       sync.Mutex
	conn     net.Conn
	client   *ssh.Client
	listener net.Listener
}

func (n *node) run() {
	defer close(n.done)

	wait := time.Second
	for {
		select {
		case <-n.stop:
			return
		default:
		}

		n.status(stateConnecting, "connecting to "+n.endpoint.Server)
		connected, err := n.attempt()
		if connected {
			// A successful login resets the backoff, like hc safe-expose.
			wait = time.Second
		}

		select {
		case <-n.stop:
			return
		default:
		}
		if err != nil {
			n.status(stateError, fmt.Sprintf("%s (retry in %s)", err.Error(), wait))
		} else if connected {
			n.status(stateDisconnected, fmt.Sprintf("connection closed (retry in %s)", wait))
		}

		timer := time.NewTimer(wait)
		select {
		case <-n.stop:
			timer.Stop()
			return
		case <-timer.C:
		}
		wait *= 2
		if wait > maxRetryWait {
			wait = maxRetryWait
		}
	}
}

// attempt runs one SSH session. connected reports whether the handshake and
// reverse forward succeeded (which resets the reconnect backoff).
func (n *node) attempt() (connected bool, err error) {
	ep := n.endpoint

	dialer, err := newTunnelDialer(ep, n.ctx)
	if err != nil {
		return false, err
	}
	conn, err := dialer()
	if err != nil {
		return false, err
	}
	n.setConn(conn)
	defer func() {
		n.setConn(nil)
		_ = conn.Close()
	}()

	sshConfig := &ssh.ClientConfig{
		User:            ep.sshUser(),
		Auth:            []ssh.AuthMethod{ssh.PublicKeys(n.signer)},
		Timeout:         sshHandshakeTimeout,
		HostKeyCallback: hostKeyChecker(n.hostKey),
	}
	sshConn, chans, reqs, err := ssh.NewClientConn(conn, "sandbox", sshConfig)
	if err != nil {
		return false, fmt.Errorf("SSH handshake with sandbox: %w", err)
	}
	client := ssh.NewClient(sshConn, chans, reqs)
	n.setClient(client)
	defer func() {
		n.setClient(nil)
		_ = client.Close()
	}()

	keepAliveDone := make(chan struct{})
	defer close(keepAliveDone)
	go keepAlive(client, keepAliveDone)

	listenAddr := ep.listenAddress()
	listener, err := client.Listen("tcp", listenAddr)
	if err != nil {
		return false, fmt.Errorf("request reverse forward %s: %w", listenAddr, err)
	}
	n.setListener(listener)
	defer func() {
		n.setListener(nil)
		_ = listener.Close()
	}()

	n.status(stateConnected, "reverse forward "+listenAddr+" ready")

	for {
		forwarded, err := listener.Accept()
		if err != nil {
			select {
			case <-n.stop:
				return true, nil
			default:
			}
			return true, fmt.Errorf("accept on reverse forward %s: %w", listenAddr, err)
		}
		go func(c net.Conn) {
			defer c.Close()
			_ = n.server.handleConn(c)
		}(forwarded)
	}
}

// hostKeyChecker returns a HostKeyCallback that accepts only the exact
// sandbox host key from the endpoint.
func hostKeyChecker(expected ssh.PublicKey) ssh.HostKeyCallback {
	return func(hostname string, remote net.Addr, key ssh.PublicKey) error {
		if !publicKeysEqual(key, expected) {
			return fmt.Errorf("sandbox host key mismatch for %s", hostname)
		}
		return nil
	}
}

// keepAlive detects silently dropped tunnels. Closing the SSH client makes
// listener.Accept fail, which ends the attempt and triggers a reconnect.
func keepAlive(client *ssh.Client, done <-chan struct{}) {
	ticker := time.NewTicker(keepAliveInterval)
	defer ticker.Stop()
	for {
		select {
		case <-done:
			return
		case <-ticker.C:
		}

		errCh := make(chan error, 1)
		go func() {
			_, _, err := client.SendRequest("keepalive@openssh.com", true, nil)
			errCh <- err
		}()
		timer := time.NewTimer(keepAliveTimeout)
		select {
		case <-done:
			timer.Stop()
			return
		case err := <-errCh:
			timer.Stop()
			if err != nil {
				_ = client.Close()
				return
			}
		case <-timer.C:
			_ = client.Close()
			return
		}
	}
}

func (n *node) stopNow() {
	n.stopOnce.Do(func() {
		close(n.stop)
		n.cancel()
	})
	n.mu.Lock()
	listener, client, conn := n.listener, n.client, n.conn
	n.mu.Unlock()
	if listener != nil {
		_ = listener.Close()
	}
	if client != nil {
		_ = client.Close()
	}
	if conn != nil {
		_ = conn.Close()
	}
	select {
	case <-n.done:
	case <-time.After(20 * time.Second):
	}
	n.notifyOnce.Do(func() {
		n.notify(stateDisconnected, "stopped")
	})
}

func (n *node) setConn(conn net.Conn) {
	n.mu.Lock()
	n.conn = conn
	n.mu.Unlock()
}

func (n *node) setClient(client *ssh.Client) {
	n.mu.Lock()
	n.client = client
	n.mu.Unlock()
}

func (n *node) setListener(listener net.Listener) {
	n.mu.Lock()
	n.listener = listener
	n.mu.Unlock()
}

func (n *node) status(state, detail string) {
	select {
	case <-n.stop:
		return
	default:
	}
	n.notify(state, detail)
}

func (n *node) notify(state, detail string) {
	if n.cb == nil {
		return
	}
	// A Kotlin callback must never take down the reconnect goroutine.
	defer func() {
		_ = recover()
	}()
	n.cb.OnStatus(state, detail)
}
