//go:build linux || darwin

package tunnel

import (
	"encoding/json"
	"fmt"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// The test binary doubles as a fake OpenVPN: TestMain sets fakeEnv, so the
// manager's child processes (os.Args[0]) run fakeOpenVPN instead of tests.
const fakeEnv = "FABRICLINK_FAKE_OPENVPN"

func TestMain(m *testing.M) {
	if os.Getenv(fakeEnv) == "1" {
		os.Exit(fakeOpenVPN())
	}
	os.Setenv(fakeEnv, "1")
	os.Exit(m.Run())
}

// fake scenario control, set per test through the environment:
//
//	FAKE_DIR       records args-<n>.json per launch
//	FAKE_SCENARIO  ok | compress | compress-notap | crash-once | options | hang |
//	               ipv6-off-windows | ipv6-off-linux | ipv6-off-macos | netsh-ipv4
//	               (compress-notap: without DCO, no TAP adapter until FAKE_DIR/tap exists;
//	               ipv6-off-*: the IPv6 address cannot be set while --ifconfig-ipv6 is given;
//	               netsh-ipv4: setting the IPv4 address fails on the first launch)
const (
	fakeUser = "alice"
	fakePass = `pa"ss\word`
)

func fakeOpenVPN() int {
	dir := os.Getenv("FAKE_DIR")
	n := 1
	for ; ; n++ {
		if _, err := os.Stat(filepath.Join(dir, fmt.Sprintf("args-%d.json", n))); os.IsNotExist(err) {
			break
		}
	}
	b, _ := json.Marshal(os.Args[1:])
	_ = os.WriteFile(filepath.Join(dir, fmt.Sprintf("args-%d.json", n)), b, 0o600)
	scenario := os.Getenv("FAKE_SCENARIO")
	args := strings.Join(os.Args[1:], " ")
	noDCO := strings.Contains(args, "--disable-dco")

	fmt.Println("OpenVPN 2.7.0 fake")
	if scenario == "options" {
		fmt.Println("Options error: Unrecognized option or missing or extra parameter(s) in profile.ovpn:3: bogus (2.7.0)")
		return 1
	}
	var sock string
	for i, a := range os.Args {
		if a == "--management" && i+1 < len(os.Args) {
			sock = os.Args[i+1]
		}
	}
	l, err := net.Listen("unix", sock)
	if err != nil {
		fmt.Println("fake: listen:", err)
		return 1
	}
	defer l.Close()
	sig := make(chan os.Signal, 1)
	if scenario == "hang" {
		signal.Ignore(syscall.SIGTERM)
	} else {
		signal.Notify(sig, syscall.SIGTERM)
	}
	go func() {
		<-sig
		fmt.Println("SIGTERM[hard,] received, process exiting")
		os.Exit(0)
	}()
	c, err := l.Accept()
	if err != nil {
		return 1
	}
	w := func(s string) { fmt.Fprint(c, s+"\r\n") }
	w(">INFO:OpenVPN Management Interface Version 5 -- type 'help' for more info")
	w(">HOLD:Waiting for hold release:0")
	// Like OpenVPN on Windows, refuse several commands in one read: the
	// client must wait for each reply.
	lines := make(chan string)
	go func() {
		defer close(lines)
		buf := make([]byte, 4096)
		var pending string
		for {
			n, err := c.Read(buf)
			if n > 0 {
				pending += string(buf[:n])
				if strings.Count(pending, "\n") > 1 {
					fmt.Println("fake: several commands in one read:", strings.Count(pending, "\n"))
					os.Exit(3)
				}
				for strings.Contains(pending, "\n") {
					l, rest, _ := strings.Cut(pending, "\n")
					pending = rest
					lines <- strings.TrimRight(l, "\r")
				}
			}
			if err != nil {
				return
			}
		}
	}()
	var user string
	holdOn, restarted := true, false
	restarts, retried := 0, false // restart-retry
	for cmd := range lines {
		w("SUCCESS: " + strings.Fields(cmd)[0])
		switch {
		case cmd == "hold off":
			holdOn = false
		case cmd == "hold release":
			if scenario == "restart-retry" && restarts == 1 && !retried {
				// The first attempt after the restart fails before connecting.
				retried = true
				fmt.Println("TLS Error: TLS key negotiation failed to occur within 60 seconds")
				w(">STATE:3,RECONNECTING,tls-error,,,,,")
				w(">HOLD:Waiting for hold release:5")
				continue
			}
			w(">STATE:1,WAIT,,,,,,")
			w(">PASSWORD:Need 'Auth' username/password")
		case strings.HasPrefix(cmd, `username "Auth" `):
			user, _ = strconv.Unquote(strings.TrimPrefix(cmd, `username "Auth" `))
		case strings.HasPrefix(cmd, `password "Auth" `):
			pass, _ := strconv.Unquote(strings.TrimPrefix(cmd, `password "Auth" `))
			if user != fakeUser || pass != fakePass {
				w(">PASSWORD:Verification Failed: 'Auth'")
				fmt.Println("AUTH: Received control message: AUTH_FAILED")
				fmt.Println("Exiting due to fatal error")
				return 1
			}
			if strings.HasPrefix(scenario, "compress") && !noDCO {
				fmt.Println("DCO version: 2.8.2")
				fmt.Println("ERROR: " + compressionRejected)
				continue
			}
			fmt.Println("PUSH: Received control message: 'PUSH_REPLY,dhcp-option DNS 10.8.0.1,route-gateway 10.8.0.1,ifconfig 10.8.0.6 255.255.255.0'")
			if _, err := os.Stat(filepath.Join(dir, "tap")); scenario == "compress-notap" && os.IsNotExist(err) {
				fmt.Println("open_tun")
				fmt.Println("create_adapter: could not talk to service: The handle is invalid.   [6]")
				fmt.Println("All tap-windows6 adapters on this system are currently in use or disabled.")
				fmt.Println("Exiting due to fatal error")
				return 1
			}
			if fatal := fakeAddressFailure(scenario, n, strings.Contains(args, "--ifconfig-ipv6")); fatal != "" {
				fmt.Print(fatal)
				return 1
			}
			fmt.Println("TUN/TAP device tun9 opened")
			w(">STATE:2,CONNECTED,SUCCESS,10.8.0.6,203.0.113.1,1194,,")
			if (scenario == "restart-once" && !restarted) || (scenario == "restart-retry" && restarts < 2) {
				// A soft restart (ping-restart) inside the same process.
				restarted = true
				restarts++
				go func() {
					time.Sleep(200 * time.Millisecond)
					fmt.Println("[server] Inactivity timeout (--ping-restart), restarting")
					w(">STATE:3,RECONNECTING,ping-restart,,,,,")
					if holdOn {
						w(">HOLD:Waiting for hold release:5")
					} else {
						w(">STATE:4,WAIT,,,,,,")
						w(">PASSWORD:Need 'Auth' username/password")
					}
				}()
			}
			if scenario == "crash-once" && n == 1 {
				time.Sleep(200 * time.Millisecond)
				fmt.Println("fake: crashing")
				return 1
			}
			go func() {
				var rx, tx uint64
				for {
					rx, tx = rx+50000, tx+20000
					w(fmt.Sprintf(">BYTECOUNT:%d,%d", rx, tx))
					time.Sleep(100 * time.Millisecond)
				}
			}()
		case cmd == "signal SIGTERM":
			if scenario == "hang" {
				continue
			}
			fmt.Println("SIGTERM[hard,] received, process exiting")
			return 0
		}
	}
	return 0
}

// fakeAddressFailure is OpenVPN's output, as each platform prints it, when it
// cannot set the tunnel interface's address.
func fakeAddressFailure(scenario string, n int, ipv6Args bool) string {
	const netsh = `NETSH: C:\WINDOWS\system32\netsh.exe `
	v4 := netsh + "interface ip set address 7 static 10.8.0.6 255.255.255.0 store=active\n"
	switch {
	case scenario == "ipv6-off-windows" && ipv6Args:
		v6 := netsh + "interface ipv6 set address 7 fd3c:1e5a:9b47::2/128 store=active\nERROR: command failed: returned error code 1\n"
		return v4 + strings.Repeat(v6, 4) + "NETSH: command failed\nExiting due to fatal error\n"
	case scenario == "ipv6-off-linux" && ipv6Args:
		return "net_addr_v6_add: fd3c:1e5a:9b47::2/64 dev tun9\nsitnl_send: rtnl: generic error (-13): Permission denied\nLinux can't add IPv6 to interface tun9\nExiting due to fatal error\n"
	case scenario == "ipv6-off-macos" && ipv6Args:
		return "/sbin/ifconfig utun9 inet6 fd3c:1e5a:9b47::2/64 mtu 1500 up\nifconfig: ioctl (SIOCAIFADDR_IN6): Operation not permitted\ngeneric BSD ifconfig inet6 failed: external program exited with error status: 1\nExiting due to fatal error\n"
	case scenario == "netsh-ipv4" && n == 1:
		return netsh + "interface ipv6 set address 7 fd3c:1e5a:9b47::2/128 store=active\n" + v4 + "ERROR: command failed: returned error code 1\nNETSH: command failed\nExiting due to fatal error\n"
	}
	return ""
}
