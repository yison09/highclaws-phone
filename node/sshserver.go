package hcnode

import (
	"bufio"
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"

	"golang.org/x/crypto/ssh"
)

// sshServer is the in-process SSH daemon that the sandbox reaches through the
// reverse-forwarded connection. It authenticates with a password and/or one
// authorized public key, turns "exec" requests and shell lines into
// Executor.Exec calls, and reports stdout, stderr and the exit status.
type sshServer struct {
	config   *ssh.ServerConfig
	executor Executor
}

func newSSHServer(password, publicKey string, executor Executor) (*sshServer, error) {
	if executor == nil {
		return nil, errors.New("executor is nil")
	}
	if password == "" && publicKey == "" {
		return nil, errors.New("ssh server: password or public key is required")
	}

	// Ephemeral host key: the sandbox side is the SSH client here, and the
	// sandbox reach-back does not pin our host key, so a fresh key per Start
	// is enough.
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate ssh host key: %w", err)
	}
	signer, err := ssh.NewSignerFromKey(priv)
	if err != nil {
		return nil, fmt.Errorf("create ssh host key signer: %w", err)
	}

	serverConfig := &ssh.ServerConfig{
		ServerVersion: "SSH-2.0-hcnode",
	}
	if password != "" {
		expected := []byte(password)
		serverConfig.PasswordCallback = func(conn ssh.ConnMetadata, provided []byte) (*ssh.Permissions, error) {
			if subtle.ConstantTimeCompare(provided, expected) == 1 {
				return nil, nil
			}
			return nil, errors.New("password authentication failed")
		}
	}
	if publicKey != "" {
		authorized, _, _, _, err := ssh.ParseAuthorizedKey([]byte(strings.TrimSpace(publicKey)))
		if err != nil {
			return nil, fmt.Errorf("parse ssh public key: %w", err)
		}
		serverConfig.PublicKeyCallback = func(conn ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
			if publicKeysEqual(key, authorized) {
				return nil, nil
			}
			return nil, errors.New("public key authentication failed")
		}
	}
	serverConfig.AddHostKey(signer)

	return &sshServer{config: serverConfig, executor: executor}, nil
}

func publicKeysEqual(a, b ssh.PublicKey) bool {
	if a == nil || b == nil {
		return false
	}
	return a.Type() == b.Type() && bytes.Equal(a.Marshal(), b.Marshal())
}

// handleConn serves one accepted TCP connection as an SSH session.
func (s *sshServer) handleConn(conn net.Conn) error {
	sconn, chans, reqs, err := ssh.NewServerConn(conn, s.config)
	if err != nil {
		_ = conn.Close()
		return err
	}
	defer sconn.Close()

	go ssh.DiscardRequests(reqs)
	for newChannel := range chans {
		if newChannel.ChannelType() != "session" {
			_ = newChannel.Reject(ssh.UnknownChannelType, "unsupported channel type")
			continue
		}
		channel, requests, err := newChannel.Accept()
		if err != nil {
			continue
		}
		go s.serveSession(channel, requests)
	}
	return nil
}

func (s *sshServer) serveSession(channel ssh.Channel, requests <-chan *ssh.Request) {
	defer channel.Close()

	for req := range requests {
		switch req.Type {
		case "exec":
			var payload struct {
				Command string
			}
			if err := ssh.Unmarshal(req.Payload, &payload); err != nil {
				if req.WantReply {
					_ = req.Reply(false, nil)
				}
				return
			}
			if req.WantReply {
				_ = req.Reply(true, nil)
			}
			res := s.exec(payload.Command)
			writeResult(channel, res)
			sendExitStatus(channel, res.ExitCode)
			return

		case "shell":
			if req.WantReply {
				_ = req.Reply(true, nil)
			}
			code := s.serveShell(channel)
			sendExitStatus(channel, code)
			return

		case "pty-req":
			// We do not emulate a terminal, but accepting the request lets
			// clients that ask for a PTY still send exec/shell requests.
			if req.WantReply {
				_ = req.Reply(true, nil)
			}

		case "env":
			// Environment variables are not used; accept so clients can
			// continue with their exec/shell request.
			if req.WantReply {
				_ = req.Reply(true, nil)
			}

		case "window-change":
			// No terminal size to track; no reply is expected.

		default:
			if req.WantReply {
				_ = req.Reply(false, nil)
			}
		}
	}
}

// serveShell reads commands line by line from the channel, runs each through
// the executor, and returns the exit code when the client sends "exit" or
// closes stdin.
func (s *sshServer) serveShell(channel ssh.Channel) int {
	reader := bufio.NewReader(channel)
	for {
		line, err := reader.ReadString('\n')
		if cmd := strings.TrimSpace(line); cmd != "" {
			if code, ok := parseExitCommand(cmd); ok {
				return code
			}
			res := s.exec(cmd)
			writeResult(channel, res)
		}
		if err != nil {
			// EOF or read error: end the shell with success.
			return 0
		}
	}
}

func (s *sshServer) exec(cmd string) (res *ExecResult) {
	defer func() {
		if r := recover(); r != nil {
			res = &ExecResult{
				Stderr:   fmt.Sprintf("executor panic: %v", r),
				ExitCode: 1,
			}
		}
	}()
	res = s.executor.Exec(cmd)
	if res == nil {
		res = &ExecResult{
			Stderr:   "executor returned nil result",
			ExitCode: 1,
		}
	}
	return res
}

func writeResult(channel ssh.Channel, res *ExecResult) {
	if len(res.Stdout) > 0 {
		_, _ = channel.Write(res.Stdout)
	}
	if res.Stderr != "" {
		_, _ = io.WriteString(channel.Stderr(), res.Stderr)
	}
}

func sendExitStatus(channel ssh.Channel, code int) {
	if code < 0 {
		code = 1
	}
	if code > 255 {
		code = 255
	}
	_, _ = channel.SendRequest("exit-status", false, ssh.Marshal(struct {
		Status uint32
	}{uint32(code)}))
}

// parseExitCommand recognizes the shell-only "exit" and "exit <code>" lines.
func parseExitCommand(cmd string) (int, bool) {
	fields := strings.Fields(cmd)
	if len(fields) == 0 || fields[0] != "exit" || len(fields) > 2 {
		return 0, false
	}
	if len(fields) == 1 {
		return 0, true
	}
	code, err := strconv.Atoi(fields[1])
	if err != nil {
		return 2, true
	}
	if code < 0 {
		code = 0
	}
	if code > 255 {
		code = 255
	}
	return code, true
}
