package main

import (
	"errors"
	"log"
	"os"
	"path/filepath"

	"golang.org/x/sys/windows/svc"
)

type winService struct{ run func() error }

func (s winService) Execute(_ []string, req <-chan svc.ChangeRequest, st chan<- svc.Status) (bool, uint32) {
	st <- svc.Status{State: svc.StartPending}
	errc := make(chan error, 1)
	go func() { errc <- s.run() }()
	st <- svc.Status{State: svc.Running, Accepts: svc.AcceptStop | svc.AcceptShutdown}
	for {
		select {
		case err := <-errc:
			log.Printf("serve exited: %v", err)
			return true, 1
		case c := <-req:
			switch c.Cmd {
			case svc.Interrogate:
				st <- c.CurrentStatus
			case svc.Stop, svc.Shutdown:
				st <- svc.Status{State: svc.StopPending}
				return false, 0
			}
		}
	}
}

func runAsPlatformService(run func() error) bool {
	isSvc, err := svc.IsWindowsService()
	if err != nil || !isSvc {
		return false
	}
	dir := `C:\ProgramData\FabricLink`
	_ = os.MkdirAll(dir, 0o700)
	if f, err := os.OpenFile(filepath.Join(dir, "service.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600); err == nil {
		log.SetOutput(f)
	}
	if err := svc.Run("fabriclink-service", winService{run}); err != nil {
		log.Printf("svc.Run: %v", err)
	}
	return true
}

func dnsHook(string) error { return errors.New("dns-hook is macOS only") }
