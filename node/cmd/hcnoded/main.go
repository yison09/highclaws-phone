// Command hcnoded is a Linux test harness: it runs the same hcnode package used
// by the Android AAR, with a local shell executor, so the tunnel + reverse SSH
// server can be verified without a phone.
package main

import (
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"syscall"

	"hcnode"
)

type localExec struct{}

func (localExec) Exec(cmd string) *hcnode.ExecResult {
	out, err := exec.Command("/bin/sh", "-c", cmd).Output()
	code := 0
	if err != nil {
		if ee, ok := err.(*exec.ExitError); ok {
			code = ee.ExitCode()
			return &hcnode.ExecResult{Stdout: out, Stderr: string(ee.Stderr), ExitCode: code}
		}
		return &hcnode.ExecResult{Stderr: err.Error(), ExitCode: 1}
	}
	return &hcnode.ExecResult{Stdout: out, ExitCode: 0}
}

type logger struct{}

func (logger) OnStatus(state, detail string) {
	fmt.Fprintf(os.Stderr, "[status] %s %s\n", state, detail)
}

func main() {
	if len(os.Args) < 3 {
		fmt.Fprintln(os.Stderr, "usage: hcnoded <endpoint> <password> [publicKeyFile]")
		os.Exit(2)
	}
	cfg := &hcnode.Config{Endpoint: os.Args[1], Password: os.Args[2]}
	if len(os.Args) > 3 {
		b, err := os.ReadFile(os.Args[3])
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		cfg.PublicKey = string(b)
	}
	if err := hcnode.Start(cfg, localExec{}, logger{}); err != nil {
		fmt.Fprintln(os.Stderr, "start:", err)
		os.Exit(1)
	}
	fmt.Fprintln(os.Stderr, "hcnoded running, ctrl-c to stop")
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM)
	<-ch
	hcnode.Stop()
}
