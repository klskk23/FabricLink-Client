// Command flctl talks to the FabricLink service; used by tests and support.
//
//	flctl hello | status | disconnect
//	flctl connect <profile.ovpn> <credentials-file>   (file: username and password lines)
//	flctl logs [after]
//	flctl watch                                       (status and log events)
//	flctl wait <state> [seconds]                      (exit 0 once the state is reached)
//	flctl call <method> [json-params]                 (any method, e.g. diag.latency)
//
// Exit codes: 0 ok, 1 usage/transport error, 3 the service returned an error
// (its code is printed), 4 wait timed out.
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"fabriclink/desktop/service/internal/ipc"
)

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	if p := os.Getenv("FABRICLINK_SOCKET"); p != "" {
		setSocket(p)
	}
	conn, err := ipc.Dial()
	if err != nil {
		fail(1, err)
	}
	c := ipc.NewClient(conn)
	defer c.Close()
	var out any
	switch os.Args[1] {
	case "hello", "status", "disconnect":
		err = c.Call(os.Args[1], nil, &out)
	case "call":
		if len(os.Args) < 3 {
			usage()
		}
		var params any
		if len(os.Args) > 3 {
			if err := json.Unmarshal([]byte(os.Args[3]), &params); err != nil {
				fail(1, fmt.Errorf("params: %w", err))
			}
		}
		err = c.Call(os.Args[2], params, &out)
	case "connect":
		if len(os.Args) < 4 {
			usage()
		}
		prof, err1 := os.ReadFile(os.Args[2])
		creds, err2 := os.ReadFile(os.Args[3])
		if err1 != nil || err2 != nil {
			fail(1, fmt.Errorf("read files: %v %v", err1, err2))
		}
		lines := strings.SplitN(strings.ReplaceAll(string(creds), "\r", ""), "\n", 3)
		if len(lines) < 2 {
			fail(1, fmt.Errorf("credentials file needs two lines"))
		}
		req := map[string]any{"profile": string(prof), "username": lines[0], "password": lines[1],
			"node": map[string]string{"id": "flctl", "name": os.Args[2]}}
		// FLCTL_TELEMETRY: a usage target {"server","enterprise","username"}
		// (username defaults to the one in the credentials file).
		if v := os.Getenv("FLCTL_TELEMETRY"); v != "" {
			var t map[string]any
			if err := json.Unmarshal([]byte(v), &t); err != nil {
				fail(1, fmt.Errorf("FLCTL_TELEMETRY: %w", err))
			}
			if _, ok := t["username"]; !ok {
				t["username"] = lines[0]
			}
			req["telemetry"] = t
		}
		err = c.Call("connect", req, &out)
	case "logs":
		after := 0
		if len(os.Args) > 2 {
			after, _ = strconv.Atoi(os.Args[2])
		}
		var r struct {
			Entries []struct {
				Seq  uint64 `json:"seq"`
				Line string `json:"line"`
			} `json:"entries"`
		}
		if err = c.Call("logs", map[string]int{"after": after}, &r); err == nil {
			for _, e := range r.Entries {
				fmt.Println(e.Line)
			}
			return
		}
	case "watch":
		if err = c.Call("subscribe", map[string]bool{"logs": true}, nil); err == nil {
			for ev := range c.Events() {
				b, _ := json.Marshal(ev.Data)
				fmt.Printf("%s %s\n", ev.Event, b)
			}
			return
		}
	case "wait":
		if len(os.Args) < 3 {
			usage()
		}
		secs := 60
		if len(os.Args) > 3 {
			secs, _ = strconv.Atoi(os.Args[3])
		}
		waitFor(c, os.Args[2], time.Duration(secs)*time.Second)
		return
	default:
		usage()
	}
	if err != nil {
		if e, ok := err.(*ipc.Error); ok {
			fmt.Fprintln(os.Stderr, e.Code)
			fail(3, e)
		}
		fail(1, err)
	}
	b, _ := json.MarshalIndent(out, "", "  ")
	fmt.Println(string(b))
}

// waitFor exits 0 when the state is reached, 3 on failure, 4 on timeout.
func waitFor(c *ipc.Client, want string, d time.Duration) {
	if err := c.Call("subscribe", nil, nil); err != nil {
		fail(1, err)
	}
	deadline := time.After(d)
	for {
		select {
		case ev, ok := <-c.Events():
			if !ok {
				fail(1, fmt.Errorf("connection closed"))
			}
			if ev.Event != "status" {
				continue
			}
			b, _ := json.Marshal(ev.Data)
			var st struct {
				State string     `json:"state"`
				Error *ipc.Error `json:"error"`
			}
			_ = json.Unmarshal(b, &st)
			if st.State == want {
				fmt.Println(string(b))
				os.Exit(0)
			}
			if st.State == "failed" && want != "failed" {
				fmt.Fprintln(os.Stderr, string(b))
				os.Exit(3)
			}
		case <-deadline:
			fmt.Fprintf(os.Stderr, "timed out waiting for %s\n", want)
			os.Exit(4)
		}
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: flctl hello|status|disconnect|logs [after]|watch|wait <state> [secs]|connect <profile> <creds>|call <method> [json]")
	os.Exit(1)
}

func fail(code int, err error) {
	fmt.Fprintln(os.Stderr, err)
	os.Exit(code)
}
