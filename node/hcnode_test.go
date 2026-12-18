package hcnode

import (
	"bufio"
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

// Test identities, generated once for the whole package: a client key (the
// endpoint "key") and a sandbox host key (the endpoint "host_key").
var (
	testClientKeyPEM string
	testClientSigner ssh.Signer
	testHostKeyLine  string
	testHostKeyPub   ssh.PublicKey
)

func init() {
	_, clientPriv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		panic(err)
	}
	signer, err := ssh.NewSignerFromKey(clientPriv)
	if err != nil {
		panic(err)
	}
	block, err := ssh.MarshalPrivateKey(clientPriv, "hcnode-test")
	if err != nil {
		panic(err)
	}
	testClientSigner = signer
	testClientKeyPEM = string(pem.EncodeToMemory(block))

	hostPub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		panic(err)
	}
	hostKey, err := ssh.NewPublicKey(hostPub)
	if err != nil {
		panic(err)
	}
	testHostKeyPub = hostKey
	testHostKeyLine = strings.TrimSpace(string(ssh.MarshalAuthorizedKey(hostKey))) + " sandbox@test"
}

func endpointJSON(port any) string {
	raw, _ := json.Marshal(map[string]any{
		"server":      "tunnel.example.com",
		"destination": "10.20.0.5",
		"uuid":        "a1b2c3d4-e5f6-4a5b-8c9d-0e1f2a3b4c5d",
		"pbk":         "c2FkQ29tcGxleFJlYWxpdHlQdWJsaWNLZXlBQUFBQQ==",
		"sid":         "abcd1234",
		"sni":         "www.microsoft.com",
		"key":         testClientKeyPEM,
		"host_key":    testHostKeyLine,
		"port":        port,
	})
	return string(raw)
}

func encodeEndpoint(t *testing.T, jsonBody string, padded bool) string {
	t.Helper()
	if padded {
		return base64.URLEncoding.EncodeToString([]byte(jsonBody))
	}
	return base64.RawURLEncoding.EncodeToString([]byte(jsonBody))
}

func TestParseEndpoint(t *testing.T) {
	ep, err := parseEndpoint(encodeEndpoint(t, endpointJSON(2222), false))
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if ep.Server != "tunnel.example.com" {
		t.Errorf("Server = %q", ep.Server)
	}
	if ep.Destination != "10.20.0.5" {
		t.Errorf("Destination = %q", ep.Destination)
	}
	if ep.UUID != "a1b2c3d4-e5f6-4a5b-8c9d-0e1f2a3b4c5d" {
		t.Errorf("UUID = %q", ep.UUID)
	}
	if ep.PBK != "c2FkQ29tcGxleFJlYWxpdHlQdWJsaWNLZXlBQUFBQQ==" {
		t.Errorf("PBK = %q", ep.PBK)
	}
	if ep.SID != "abcd1234" {
		t.Errorf("SID = %q", ep.SID)
	}
	if ep.SNI != "www.microsoft.com" {
		t.Errorf("SNI = %q", ep.SNI)
	}
	if ep.Key != testClientKeyPEM {
		t.Errorf("Key mismatch: got %q", ep.Key)
	}
	if ep.HostKey != testHostKeyLine {
		t.Errorf("HostKey = %q, want %q", ep.HostKey, testHostKeyLine)
	}
	if ep.portString() != "2222" {
		t.Errorf("port = %q, want 2222", ep.portString())
	}
	if ep.sshUser() != "tunnel2222" {
		t.Errorf("sshUser = %q, want tunnel2222", ep.sshUser())
	}
	if ep.dialAddress() != "10.20.0.5:2022" {
		t.Errorf("dialAddress = %q, want 10.20.0.5:2022", ep.dialAddress())
	}
	if ep.listenAddress() != "127.0.0.1:2222" {
		t.Errorf("listenAddress = %q", ep.listenAddress())
	}
}

func TestParseEndpointVariants(t *testing.T) {
	// Padded base64url also decodes.
	ep, err := parseEndpoint(encodeEndpoint(t, endpointJSON(2222), true))
	if err != nil {
		t.Fatalf("padded parse: %v", err)
	}
	if ep.portString() != "2222" {
		t.Errorf("padded port = %q", ep.portString())
	}

	// Port as a JSON string is accepted.
	ep, err = parseEndpoint(encodeEndpoint(t, endpointJSON("2223"), false))
	if err != nil {
		t.Fatalf("string port parse: %v", err)
	}
	if ep.portString() != "2223" {
		t.Errorf("string port = %q", ep.portString())
	}

	// Destination with an explicit port is kept as is.
	withPort, _ := json.Marshal(map[string]any{
		"server": "tunnel.example.com", "destination": "10.20.0.5:443",
		"uuid": "u", "pbk": "p", "sni": "sni", "key": testClientKeyPEM,
		"host_key": testHostKeyLine, "port": 2222,
	})
	ep, err = parseEndpoint(base64.RawURLEncoding.EncodeToString(withPort))
	if err != nil {
		t.Fatalf("parse with port: %v", err)
	}
	if ep.dialAddress() != "10.20.0.5:443" {
		t.Errorf("explicit-port dialAddress = %q", ep.dialAddress())
	}

	// IPv6 destination gets brackets and the default port.
	v6, _ := json.Marshal(map[string]any{
		"server": "tunnel.example.com", "destination": "2001:db8::5",
		"uuid": "u", "pbk": "p", "sni": "sni", "key": testClientKeyPEM,
		"host_key": testHostKeyLine, "port": 2222,
	})
	ep, err = parseEndpoint(base64.RawURLEncoding.EncodeToString(v6))
	if err != nil {
		t.Fatalf("parse v6: %v", err)
	}
	if ep.dialAddress() != "[2001:db8::5]:2022" {
		t.Errorf("v6 dialAddress = %q", ep.dialAddress())
	}
}

func TestParseEndpointErrors(t *testing.T) {
	cases := []struct {
		name string
		in   string
		want string
	}{
		{"empty", "", "endpoint is empty"},
		{"not base64url", "!!!not base64url!!!", "not valid base64url"},
		{"not json", encodeEndpoint(t, "not json", false), "not valid JSON"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := parseEndpoint(tc.in)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("err = %v, want substring %q", err, tc.want)
			}
		})
	}

	// Missing fields are listed by name.
	for _, name := range []string{"server", "destination", "uuid", "pbk", "sni", "key", "host_key", "port"} {
		body := map[string]any{
			"server": "s", "destination": "d", "uuid": "u", "pbk": "p",
			"sni": "sni", "key": testClientKeyPEM, "host_key": testHostKeyLine, "port": 2222,
		}
		delete(body, name)
		raw, _ := json.Marshal(body)
		_, err := parseEndpoint(base64.RawURLEncoding.EncodeToString(raw))
		if err == nil || !strings.Contains(err.Error(), "missing required field(s): "+name) {
			t.Errorf("missing %s: err = %v", name, err)
		}
	}

	// Invalid port.
	body := map[string]any{
		"server": "s", "destination": "d", "uuid": "u", "pbk": "p",
		"sni": "sni", "key": testClientKeyPEM, "host_key": testHostKeyLine, "port": 70000,
	}
	raw, _ := json.Marshal(body)
	_, err := parseEndpoint(base64.RawURLEncoding.EncodeToString(raw))
	if err == nil || !strings.Contains(err.Error(), "not a valid TCP port") {
		t.Fatalf("bad port err = %v", err)
	}
}

func TestEndpointCredentialsParse(t *testing.T) {
	ep, err := parseEndpoint(encodeEndpoint(t, endpointJSON(2222), false))
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	signer, err := ssh.ParsePrivateKey([]byte(ep.Key))
	if err != nil {
		t.Fatalf("endpoint key unparseable: %v", err)
	}
	if !publicKeysEqual(signer.PublicKey(), testClientSigner.PublicKey()) {
		t.Fatal("endpoint key does not match the test client key")
	}
	hostKey, _, _, _, err := ssh.ParseAuthorizedKey([]byte(strings.TrimSpace(ep.HostKey)))
	if err != nil {
		t.Fatalf("endpoint host_key unparseable: %v", err)
	}
	if !publicKeysEqual(hostKey, testHostKeyPub) {
		t.Fatal("endpoint host_key does not match the test host key")
	}
}

func TestStrictHostKeyCallback(t *testing.T) {
	check := hostKeyChecker(testHostKeyPub)
	if err := check("sandbox", nil, testHostKeyPub); err != nil {
		t.Errorf("matching key rejected: %v", err)
	}
	if err := check("sandbox", nil, nil); err == nil {
		t.Error("nil key accepted")
	}
	otherPub, _, _ := ed25519.GenerateKey(rand.Reader)
	otherKey, _ := ssh.NewPublicKey(otherPub)
	if err := check("sandbox", nil, otherKey); err == nil {
		t.Error("mismatched key accepted")
	}
}

// fakeExecutor records commands and answers a few well-known ones.
type fakeExecutor struct {
	mu   sync.Mutex
	cmds []string
}

func (f *fakeExecutor) Exec(cmd string) *ExecResult {
	f.mu.Lock()
	f.cmds = append(f.cmds, cmd)
	f.mu.Unlock()
	switch {
	case cmd == "nil":
		return nil
	case cmd == "fail":
		return &ExecResult{Stderr: "boom\n", ExitCode: 3}
	case cmd == "both":
		return &ExecResult{Stdout: []byte("out\n"), Stderr: "err\n", ExitCode: 7}
	default:
		if arg, ok := strings.CutPrefix(cmd, "echo "); ok {
			return &ExecResult{Stdout: []byte(arg + "\n")}
		}
		return &ExecResult{Stderr: "unknown command: " + cmd + "\n", ExitCode: 127}
	}
}

func (f *fakeExecutor) recorded() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.cmds...)
}

// bufferedConn puts a small in-memory write queue in front of an unbuffered
// net.Pipe. Both SSH peers write their version banner before reading the
// other's, which deadlocks on a bare net.Pipe but not on a buffered socket.
type bufferedConn struct {
	net.Conn
	mu     sync.Mutex
	cond   *sync.Cond
	queue  [][]byte
	closed bool
	err    error
}

func newBufferedConn(conn net.Conn) *bufferedConn {
	b := &bufferedConn{Conn: conn}
	b.cond = sync.NewCond(&b.mu)
	go b.flushLoop()
	return b
}

func (b *bufferedConn) Write(p []byte) (int, error) {
	b.mu.Lock()
	if b.closed {
		err := b.err
		b.mu.Unlock()
		if err == nil {
			err = net.ErrClosed
		}
		return 0, err
	}
	b.queue = append(b.queue, append([]byte(nil), p...))
	b.cond.Signal()
	b.mu.Unlock()
	return len(p), nil
}

func (b *bufferedConn) flushLoop() {
	for {
		b.mu.Lock()
		for len(b.queue) == 0 && !b.closed {
			b.cond.Wait()
		}
		if len(b.queue) == 0 {
			b.mu.Unlock()
			return
		}
		chunk := b.queue[0]
		b.queue = b.queue[1:]
		b.mu.Unlock()
		if _, err := b.Conn.Write(chunk); err != nil {
			b.mu.Lock()
			if b.err == nil {
				b.err = err
			}
			b.closed = true
			b.cond.Broadcast()
			b.mu.Unlock()
			return
		}
	}
}

func (b *bufferedConn) Close() error {
	b.mu.Lock()
	b.closed = true
	b.cond.Broadcast()
	b.mu.Unlock()
	return b.Conn.Close()
}

// startTestServer runs a real in-process sshServer over a net.Pipe so the
// tests drive it with a standard x/crypto/ssh client.
func startTestServer(t *testing.T, password, publicKey string, exec Executor) net.Conn {
	t.Helper()
	srv, err := newSSHServer(password, publicKey, exec)
	if err != nil {
		t.Fatalf("newSSHServer: %v", err)
	}
	clientConn, serverConn := net.Pipe()
	clientConn = newBufferedConn(clientConn)
	serverConn = newBufferedConn(serverConn)
	go func() {
		_ = srv.handleConn(serverConn)
	}()
	t.Cleanup(func() {
		_ = clientConn.Close()
	})
	return clientConn
}

func dialTestClient(t *testing.T, conn net.Conn, auth ssh.AuthMethod) *ssh.Client {
	t.Helper()
	cc, chans, reqs, err := ssh.NewClientConn(conn, "phone", &ssh.ClientConfig{
		User:            "tester",
		Auth:            []ssh.AuthMethod{auth},
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		Timeout:         10 * time.Second,
	})
	if err != nil {
		t.Fatalf("ssh handshake: %v", err)
	}
	client := ssh.NewClient(cc, chans, reqs)
	t.Cleanup(func() {
		_ = client.Close()
	})
	return client
}

func expectAuthFailure(t *testing.T, conn net.Conn, auth ssh.AuthMethod) {
	t.Helper()
	cc, _, _, err := ssh.NewClientConn(conn, "phone", &ssh.ClientConfig{
		User:            "tester",
		Auth:            []ssh.AuthMethod{auth},
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		Timeout:         10 * time.Second,
	})
	if err == nil {
		if cc != nil {
			_ = cc.Close()
		}
		t.Fatal("expected SSH authentication to fail")
	}
	_ = conn.Close()
}

func TestSSHServerPasswordExec(t *testing.T) {
	exec := &fakeExecutor{}
	conn := startTestServer(t, "s3cret", "", exec)
	client := dialTestClient(t, conn, ssh.Password("s3cret"))

	// exec: stdout only, exit 0.
	session, err := client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	out, err := session.Output("echo hello")
	if err != nil {
		t.Fatalf("Output(echo hello): %v", err)
	}
	if string(out) != "hello\n" {
		t.Errorf("stdout = %q, want %q", out, "hello\n")
	}
	_ = session.Close()

	// exec: stdout, stderr and exit status all reported.
	session, err = client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	var stdout, stderr bytes.Buffer
	session.Stdout = &stdout
	session.Stderr = &stderr
	err = session.Run("both")
	var exitErr *ssh.ExitError
	if !errors.As(err, &exitErr) {
		t.Fatalf("Run(both) err = %v, want *ssh.ExitError", err)
	}
	if exitErr.ExitStatus() != 7 {
		t.Errorf("exit status = %d, want 7", exitErr.ExitStatus())
	}
	if stdout.String() != "out\n" {
		t.Errorf("stdout = %q, want %q", stdout.String(), "out\n")
	}
	if stderr.String() != "err\n" {
		t.Errorf("stderr = %q, want %q", stderr.String(), "err\n")
	}
	_ = session.Close()

	// exec: stderr only, exit 3.
	session, err = client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	var stderr2 bytes.Buffer
	session.Stderr = &stderr2
	err = session.Run("fail")
	if !errors.As(err, &exitErr) || exitErr.ExitStatus() != 3 {
		t.Fatalf("Run(fail) err = %v, want exit 3", err)
	}
	if stderr2.String() != "boom\n" {
		t.Errorf("stderr = %q, want %q", stderr2.String(), "boom\n")
	}
	_ = session.Close()

	// A nil executor result degrades to exit 1 with a message.
	session, err = client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	var nilStderr bytes.Buffer
	session.Stderr = &nilStderr
	err = session.Run("nil")
	if !errors.As(err, &exitErr) || exitErr.ExitStatus() != 1 {
		t.Fatalf("Run(nil) err = %v, want exit 1", err)
	}
	if !strings.Contains(nilStderr.String(), "executor returned nil result") {
		t.Errorf("stderr = %q, want nil-result message", nilStderr.String())
	}
	_ = session.Close()

	want := []string{"echo hello", "both", "fail", "nil"}
	got := exec.recorded()
	if len(got) != len(want) {
		t.Fatalf("executor commands = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("cmd[%d] = %q, want %q", i, got[i], want[i])
		}
	}
}

func TestSSHServerRejectsWrongPassword(t *testing.T) {
	exec := &fakeExecutor{}
	conn := startTestServer(t, "s3cret", "", exec)
	expectAuthFailure(t, conn, ssh.Password("wrong"))
}

func TestSSHServerNoAuthConfigured(t *testing.T) {
	if _, err := newSSHServer("", "", &fakeExecutor{}); err == nil {
		t.Fatal("expected error when neither password nor public key is set")
	}
	if _, err := newSSHServer("pw", "", nil); err == nil {
		t.Fatal("expected error for nil executor")
	}
}

func TestSSHServerPublicKeyAuth(t *testing.T) {
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	signer, err := ssh.NewSignerFromKey(priv)
	if err != nil {
		t.Fatalf("signer: %v", err)
	}
	authorized := string(ssh.MarshalAuthorizedKey(signer.PublicKey()))

	exec := &fakeExecutor{}
	conn := startTestServer(t, "", authorized, exec)
	client := dialTestClient(t, conn, ssh.PublicKeys(signer))
	session, err := client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	out, err := session.Output("echo pubkey")
	if err != nil {
		t.Fatalf("Output: %v", err)
	}
	if string(out) != "pubkey\n" {
		t.Errorf("stdout = %q, want %q", out, "pubkey\n")
	}
	_ = session.Close()

	// A different key must be rejected.
	_, otherPriv, _ := ed25519.GenerateKey(rand.Reader)
	otherSigner, _ := ssh.NewSignerFromKey(otherPriv)
	exec2 := &fakeExecutor{}
	conn2 := startTestServer(t, "", authorized, exec2)
	expectAuthFailure(t, conn2, ssh.PublicKeys(otherSigner))

	// Invalid authorized_keys input is rejected at construction.
	if _, err := newSSHServer("", "not a public key", &fakeExecutor{}); err == nil {
		t.Fatal("expected error for invalid public key")
	}
}

func TestSSHServerShell(t *testing.T) {
	exec := &fakeExecutor{}
	conn := startTestServer(t, "pw", "", exec)
	client := dialTestClient(t, conn, ssh.Password("pw"))

	session, err := client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	stdin, err := session.StdinPipe()
	if err != nil {
		t.Fatalf("StdinPipe: %v", err)
	}
	stdout, err := session.StdoutPipe()
	if err != nil {
		t.Fatalf("StdoutPipe: %v", err)
	}
	stderr, err := session.StderrPipe()
	if err != nil {
		t.Fatalf("StderrPipe: %v", err)
	}
	if err := session.Shell(); err != nil {
		t.Fatalf("Shell: %v", err)
	}

	outReader := bufio.NewReader(stdout)
	errReader := bufio.NewReader(stderr)

	// Simple command: stdout comes back line by line.
	if _, err := io.WriteString(stdin, "echo shell-one\n"); err != nil {
		t.Fatalf("write shell command: %v", err)
	}
	line, err := outReader.ReadString('\n')
	if err != nil {
		t.Fatalf("read stdout: %v", err)
	}
	if line != "shell-one\n" {
		t.Errorf("stdout line = %q, want %q", line, "shell-one\n")
	}

	// stderr is separate from stdout.
	if _, err := io.WriteString(stdin, "both\n"); err != nil {
		t.Fatalf("write both: %v", err)
	}
	outLine, err := outReader.ReadString('\n')
	if err != nil {
		t.Fatalf("read stdout: %v", err)
	}
	if outLine != "out\n" {
		t.Errorf("stdout line = %q, want %q", outLine, "out\n")
	}
	errLine, err := errReader.ReadString('\n')
	if err != nil {
		t.Fatalf("read stderr: %v", err)
	}
	if errLine != "err\n" {
		t.Errorf("stderr line = %q, want %q", errLine, "err\n")
	}

	// exit terminates the shell with the given status.
	if _, err := io.WriteString(stdin, "exit 5\n"); err != nil {
		t.Fatalf("write exit: %v", err)
	}
	err = session.Wait()
	var exitErr *ssh.ExitError
	if !errors.As(err, &exitErr) {
		t.Fatalf("Wait err = %v, want *ssh.ExitError", err)
	}
	if exitErr.ExitStatus() != 5 {
		t.Errorf("exit status = %d, want 5", exitErr.ExitStatus())
	}

	if got := exec.recorded(); len(got) != 2 || got[0] != "echo shell-one" || got[1] != "both" {
		t.Errorf("executor commands = %v, want [echo shell-one both]", got)
	}
}

func TestSSHServerShellExit(t *testing.T) {
	exec := &fakeExecutor{}
	conn := startTestServer(t, "pw", "", exec)
	client := dialTestClient(t, conn, ssh.Password("pw"))

	// Bare "exit" ends the shell with status 0.
	session, err := client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	stdin, err := session.StdinPipe()
	if err != nil {
		t.Fatalf("StdinPipe: %v", err)
	}
	if _, err := session.StdoutPipe(); err != nil {
		t.Fatalf("StdoutPipe: %v", err)
	}
	if err := session.Shell(); err != nil {
		t.Fatalf("Shell: %v", err)
	}
	if _, err := io.WriteString(stdin, "exit\n"); err != nil {
		t.Fatalf("write exit: %v", err)
	}
	if err := session.Wait(); err != nil {
		t.Fatalf("Wait after exit = %v, want nil (exit 0)", err)
	}

	// EOF without exit also ends the shell with status 0.
	session2, err := client.NewSession()
	if err != nil {
		t.Fatalf("NewSession: %v", err)
	}
	stdin2, err := session2.StdinPipe()
	if err != nil {
		t.Fatalf("StdinPipe: %v", err)
	}
	if _, err := session2.StdoutPipe(); err != nil {
		t.Fatalf("StdoutPipe: %v", err)
	}
	if err := session2.Shell(); err != nil {
		t.Fatalf("Shell: %v", err)
	}
	if _, err := io.WriteString(stdin2, "echo last\n"); err != nil {
		t.Fatalf("write: %v", err)
	}
	if err := stdin2.Close(); err != nil {
		t.Fatalf("close stdin: %v", err)
	}
	if err := session2.Wait(); err != nil {
		t.Fatalf("Wait after EOF = %v, want nil (exit 0)", err)
	}
	if got := exec.recorded(); len(got) != 1 || got[0] != "echo last" {
		t.Errorf("executor commands = %v, want [echo last]", got)
	}
}

func TestParseExitCommand(t *testing.T) {
	cases := []struct {
		cmd  string
		code int
		ok   bool
	}{
		{"exit", 0, true},
		{"exit 5", 5, true},
		{"exit 0", 0, true},
		{"exit 300", 255, true},
		{"exit -1", 0, true},
		{"exit foo", 2, true},
		{"exit 5 6", 0, false},
		{"echo exit", 0, false},
		{"exited", 0, false},
		{"", 0, false},
	}
	for _, tc := range cases {
		code, ok := parseExitCommand(tc.cmd)
		if ok != tc.ok || (ok && code != tc.code) {
			t.Errorf("parseExitCommand(%q) = (%d, %v), want (%d, %v)", tc.cmd, code, ok, tc.code, tc.ok)
		}
	}
}

func TestVersionAndValidation(t *testing.T) {
	if Version() == "" {
		t.Fatal("Version() is empty")
	}

	// Start validation errors, nothing is left running.
	if err := Start(nil, &fakeExecutor{}, nil); err == nil {
		t.Error("Start(nil, ...) should fail")
	}
	if err := Start(&Config{Endpoint: endpointJSON(2222)}, &fakeExecutor{}, nil); err == nil {
		t.Error("Start with unencoded endpoint should fail")
	}
	if err := Start(&Config{Endpoint: encodeEndpoint(t, endpointJSON(2222), false)}, nil, nil); err == nil {
		t.Error("Start with nil executor should fail")
	}
	Stop() // no-op, must not panic

	activeMu.Lock()
	running := active
	activeMu.Unlock()
	if running != nil {
		t.Fatal("failed Start left a node active")
	}
}

func TestPublicKeysEqual(t *testing.T) {
	_, a, _ := ed25519.GenerateKey(rand.Reader)
	keyA, _ := ssh.NewPublicKey(a.Public().(ed25519.PublicKey))
	if !publicKeysEqual(keyA, keyA) {
		t.Error("same key should be equal")
	}
	if publicKeysEqual(keyA, nil) || publicKeysEqual(nil, keyA) {
		t.Error("nil keys should not be equal")
	}
	_, b, _ := ed25519.GenerateKey(rand.Reader)
	keyB, _ := ssh.NewPublicKey(b.Public().(ed25519.PublicKey))
	if publicKeysEqual(keyA, keyB) {
		t.Error("different keys should not be equal")
	}
}
