//go:build tools

package hcnode

// Keeps golang.org/x/mobile in go.mod so `gomobile bind` can run.
import _ "golang.org/x/mobile/bind"
