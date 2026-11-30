// Command fabriclink-service is the M0 spike of the privileged desktop service.
//
//	fabriclink-service serve            run in the foreground (launchd / console)
//	fabriclink-service dns-hook up|down OpenVPN hook (macOS)
//
// On Windows the binary detects the service control manager and runs as a service.
package main

import (
	"errors"
	"fmt"
	"log"
	"os"

	"fabriclink/spikes/desktop/internal/ipc"
	"fabriclink/spikes/desktop/internal/tunnel"
)

func main() {
	if len(os.Args) > 2 && os.Args[1] == "dns-hook" {
		if err := dnsHook(os.Args[2]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if handled := runAsPlatformService(serve); handled {
		return
	}
	if len(os.Args) < 2 || os.Args[1] != "serve" {
		fmt.Fprintln(os.Stderr, "usage: fabriclink-service serve | dns-hook up|down")
		os.Exit(2)
	}
	if err := serve(); err != nil {
		log.Fatal(err)
	}
}

func serve() error {
	m := tunnel.NewManager()
	authz := func(c *ipc.Caller) error {
		if !c.Interactive {
			return errors.New("caller is not the interactive console user")
		}
		return nil
	}
	h := func(c *ipc.Caller, r *ipc.Request) *ipc.Response {
		switch r.Cmd {
		case "whoami":
			return &ipc.Response{OK: true, Caller: c}
		case "connect":
			if err := m.Connect(c.UID, r.Profile, r.Username, r.Password); err != nil {
				return &ipc.Response{Error: err.Error()}
			}
			return &ipc.Response{OK: true, State: "connecting", Owner: c.UID}
		case "status":
			st, dco, owner, lg := m.Status(60)
			return &ipc.Response{OK: true, State: st, DCO: dco, Owner: owner, Log: lg}
		case "disconnect":
			if err := m.Disconnect(c.UID); err != nil {
				return &ipc.Response{Error: err.Error()}
			}
			return &ipc.Response{OK: true}
		}
		return &ipc.Response{Error: "unknown command"}
	}
	log.Printf("fabriclink-service listening")
	return ipc.Listen(authz, h)
}
