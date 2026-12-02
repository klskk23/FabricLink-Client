// Command fakeserver stands in for the FabricLink server's usage endpoints
// in the Linux integration test: it registers any device and appends every
// report to a JSON-lines file.
package main

import (
	"encoding/json"
	"io"
	"log"
	"net/http"
	"os"
	"sync"
	"time"
)

func main() {
	out := os.Args[1]
	var mu sync.Mutex
	http.HandleFunc("/client/v1/devices", func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		if f, err := os.OpenFile(out+".reg", os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644); err == nil {
			_, _ = f.Write(append(b, '\n'))
			_ = f.Close()
		}
		mu.Unlock()
		w.WriteHeader(http.StatusCreated)
		_ = json.NewEncoder(w).Encode(map[string]string{"device": "0123456789abcdef", "token": "it-token"})
	})
	http.HandleFunc("/client/v1/telemetry", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer it-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		f, err := os.OpenFile(out, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)
		if err == nil {
			_, _ = f.Write(append(b, '\n'))
			_ = f.Close()
		}
		mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	})
	// While <out>.takeover exists, another device "just connected" to
	// every node as the same account.
	http.HandleFunc("/client/v1/conflicts", func(w http.ResponseWriter, r *http.Request) {
		devices := []map[string]any{}
		if _, err := os.Stat(out + ".takeover"); err == nil {
			devices = append(devices, map[string]any{"name": "OTHER-PC", "platform": "windows", "started_at": time.Now().UTC()})
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"devices": devices})
	})
	log.Fatal(http.ListenAndServe("127.0.0.1:18080", nil))
}
