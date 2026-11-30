// Command flctl is an unprivileged test client for the spike service.
//
//	flctl whoami | status | disconnect
//	flctl connect <profile.ovpn> <creds.txt>
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"strings"

	"fabriclink/spikes/desktop/internal/ipc"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: flctl whoami|status|disconnect|connect <profile> <creds>")
		os.Exit(2)
	}
	req := ipc.Request{Cmd: os.Args[1]}
	if req.Cmd == "connect" {
		prof, err1 := os.ReadFile(os.Args[2])
		creds, err2 := os.ReadFile(os.Args[3])
		if err1 != nil || err2 != nil {
			fmt.Fprintln(os.Stderr, "cannot read profile/creds")
			os.Exit(2)
		}
		lines := strings.SplitN(strings.ReplaceAll(string(creds), "\r", ""), "\n", 3)
		req.Profile, req.Username, req.Password = string(prof), lines[0], lines[1]
	}
	conn, err := ipc.Dial()
	if err != nil {
		fmt.Printf(`{"ok":false,"error":%q}`+"\n", "dial: "+err.Error())
		os.Exit(4)
	}
	defer conn.Close()
	b, _ := json.Marshal(req)
	if _, err := conn.Write(append(b, '\n')); err != nil {
		fmt.Printf(`{"ok":false,"error":%q}`+"\n", "write: "+err.Error())
		os.Exit(4)
	}
	line, _ := bufio.NewReader(conn).ReadString('\n')
	fmt.Print(line)
	var resp ipc.Response
	if json.Unmarshal([]byte(line), &resp) != nil || !resp.OK {
		os.Exit(3)
	}
}
