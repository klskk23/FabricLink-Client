// Command fabriclink-service is the privileged desktop service: it runs
// OpenVPN for the logged-in user and answers the desktop app over a local
// named pipe (Windows) or Unix socket (macOS, Linux).
//
//	fabriclink-service serve    run in the foreground (launchd, tests)
//	fabriclink-service dns-hook up|down <token>    (macOS; run by OpenVPN)
//	fabriclink-service install | uninstall | stop    (Windows; used by the installer)
//
// On Windows the binary detects the service control manager and runs as the
// "fabriclink-service" service.
package main

import (
	"fmt"
	"log"
	"os"
	"os/signal"
	"syscall"
	"time"

	"fabriclink/desktop/service/internal/dnsmac"
	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/logbuf"
	"fabriclink/desktop/service/internal/service"
	"fabriclink/desktop/service/internal/tunnel"
)

func main() {
	// OpenVPN's DNS hook: handled before anything else and exits quickly.
	if handled, err := dnsmac.HandleHook(os.Args[1:], os.Environ()); handled {
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if len(os.Args) > 1 && (os.Args[1] == "version" || os.Args[1] == "--version") {
		fmt.Println(service.Version)
		return
	}
	if handled, err := adminCommand(os.Args); handled {
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if runAsPlatformService(run) {
		return
	}
	if len(os.Args) < 2 || os.Args[1] != "serve" {
		fmt.Fprintln(os.Stderr, "usage: fabriclink-service serve | version | install | uninstall | stop")
		os.Exit(2)
	}
	stop := make(chan struct{})
	go func() {
		sig := make(chan os.Signal, 1)
		signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)
		<-sig
		close(stop)
	}()
	if err := run(stop); err != nil {
		log.Fatal(err)
	}
}

// run serves until stop is closed, then stops any tunnel.
func run(stop <-chan struct{}) error {
	hooks, stopDNS := startDNS()
	defer stopDNS() // runs after m.Shutdown below
	m := tunnel.NewManager(tunnel.Config{
		OpenVPN: os.Getenv("FABRICLINK_OPENVPN"),
		Log:     logbuf.New(2000, func(e logbuf.Entry) { log.Print(e.Line) }),
		Hooks:   hooks,
	})
	errc := make(chan error, 1)
	go func() { errc <- ipc.Listen(service.Authorize, &service.Service{M: m}) }()
	log.Printf("fabriclink-service %s started", service.Version)
	select {
	case err := <-errc:
		m.Shutdown(20 * time.Second)
		return err
	case <-stop:
		log.Printf("stopping")
		m.Shutdown(20 * time.Second)
		return nil
	}
}
