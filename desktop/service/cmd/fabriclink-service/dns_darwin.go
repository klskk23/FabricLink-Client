package main

import (
	"log"
	"time"

	"fabriclink/desktop/service/internal/dnsmac"
	"fabriclink/desktop/service/internal/tunnel"
)

// startDNS recovers DNS left by an earlier service process (journal), then
// retries retained restores and reclaims dead owners every five seconds. The
// returned function stops that and releases this process's owners; call it
// after the tunnel has stopped.
func startDNS() (tunnel.LaunchHooks, func()) {
	if err := dnsmac.Initialize(); err != nil {
		log.Printf("DNS recovery incomplete; retained journal will be retried: %v", err)
	}
	done, finished := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(finished)
		last := ""
		for {
			select {
			case <-done:
				return
			case <-time.After(5 * time.Second):
			}
			msg := ""
			if err := dnsmac.Recover(); err != nil {
				msg = err.Error()
			}
			if msg != last && msg != "" {
				log.Printf("DNS recovery incomplete; journal retained for retry: %s", msg)
			}
			last = msg
		}
	}()
	return dnsmac.Hooks{}, func() {
		close(done)
		<-finished
		if err := dnsmac.Shutdown(); err != nil {
			log.Printf("DNS recovery incomplete; journal retained for next start: %v", err)
		}
	}
}
