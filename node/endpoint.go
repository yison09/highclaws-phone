package hcnode

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"unicode"
)

const reverseSSHPort = "2022"

// endpoint is the decoded form of Config.Endpoint: base64url (unpadded) JSON
// with the sandbox transport fields and the SSH client credentials.
type endpoint struct {
	Server      string     `json:"server"`
	Destination string     `json:"destination"`
	UUID        string     `json:"uuid"`
	PBK         string     `json:"pbk"`
	SID         string     `json:"sid"`
	SNI         string     `json:"sni"`
	Key         string     `json:"key"`
	HostKey     string     `json:"host_key"`
	Port        portString `json:"port"`
}

// portString accepts both a JSON number (the format emitted by hc) and a
// quoted string for the port field.
type portString string

func (p *portString) UnmarshalJSON(data []byte) error {
	data = bytes.TrimSpace(data)
	if len(data) == 0 {
		return errors.New("empty value")
	}
	if data[0] == '"' {
		var s string
		if err := json.Unmarshal(data, &s); err != nil {
			return err
		}
		*p = portString(s)
		return nil
	}
	var n json.Number
	if err := json.Unmarshal(data, &n); err != nil {
		return fmt.Errorf("expected number or string: %w", err)
	}
	*p = portString(n.String())
	return nil
}

// parseEndpoint decodes and validates a Config.Endpoint value.
func parseEndpoint(value string) (*endpoint, error) {
	raw := strings.TrimSpace(value)
	if raw == "" {
		return nil, errors.New("endpoint is empty")
	}
	data, err := decodeBase64URL(raw)
	if err != nil {
		return nil, fmt.Errorf("endpoint is not valid base64url: %w", err)
	}
	var ep endpoint
	if err := json.Unmarshal(data, &ep); err != nil {
		return nil, fmt.Errorf("endpoint is not valid JSON: %w", err)
	}
	if err := ep.validate(); err != nil {
		return nil, err
	}
	return &ep, nil
}

func decodeBase64URL(s string) ([]byte, error) {
	// Phone keyboards and chat apps sometimes insert line breaks or spaces;
	// strip all whitespace before decoding.
	var b strings.Builder
	for _, r := range s {
		if unicode.IsSpace(r) || r == '\u200b' || r == '\ufeff' {
			continue
		}
		b.WriteRune(r)
	}
	s = strings.NewReplacer("+", "-", "/", "_").Replace(b.String())
	// Endpoints from `hc sandbox get-endpoint` are unpadded base64url.
	if data, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(s, "=")); err == nil {
		return data, nil
	}
	return nil, fmt.Errorf("invalid base64url encoding (length %d)", len(s))
}

func (e *endpoint) validate() error {
	required := []struct {
		name  string
		value string
	}{
		{"server", e.Server},
		{"destination", e.Destination},
		{"uuid", e.UUID},
		{"pbk", e.PBK},
		{"sni", e.SNI},
		{"key", e.Key},
		{"host_key", e.HostKey},
		{"port", e.portString()},
	}
	var missing []string
	for _, field := range required {
		if strings.TrimSpace(field.value) == "" {
			missing = append(missing, field.name)
		}
	}
	if len(missing) > 0 {
		return fmt.Errorf("endpoint missing required field(s): %s", strings.Join(missing, ", "))
	}
	port, err := strconv.Atoi(e.portString())
	if err != nil || port < 1 || port > 65535 {
		return fmt.Errorf("endpoint port %q is not a valid TCP port", e.portString())
	}
	return nil
}

// portString returns the sandbox reverse-forward port as a decimal string.
func (e *endpoint) portString() string {
	return strings.TrimSpace(string(e.Port))
}

// portNumber returns the sandbox reverse-forward port.
func (e *endpoint) portNumber() int {
	port, _ := strconv.Atoi(e.portString())
	return port
}

// dialAddress is the tunnel destination: destination:2022 unless the
// endpoint already carries an explicit port.
func (e *endpoint) dialAddress() string {
	dest := strings.TrimSpace(e.Destination)
	if host, port, err := net.SplitHostPort(dest); err == nil && host != "" && port != "" {
		return dest
	}
	return net.JoinHostPort(dest, reverseSSHPort)
}

// sshUser is the sandbox SSH account for this device's reverse forward.
func (e *endpoint) sshUser() string {
	return "tunnel" + e.portString()
}

// listenAddress is the address bound on the sandbox side by tcpip-forward.
func (e *endpoint) listenAddress() string {
	return net.JoinHostPort("127.0.0.1", e.portString())
}
