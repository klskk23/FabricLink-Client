package profile

import "testing"

func TestCheckDenylist(t *testing.T) {
	cases := map[string][]int{
		"client\ndev tun\nauth-user-pass\nverb 3\n":                      nil,
		"script-security 1\nscript-security 3\n":                         nil,
		"up /tmp/x.sh\n--down y\n":                                       {1, 2},
		"<ca>\nup inside-pem-is-ignored\n</ca>\nca /etc/ca.pem\n":        {4},
		"tls-auth 1\nauth-user-pass /etc/p.txt\nplugin a.so\n":           {2, 3},
		"<connection>\nremote a 1194\nup /x\n</connection>\n":            {3},
		"<CA>\nup x\n</CA>\r\nUP y\r\n":                                  {4},
		"<tls-crypt>\nlog /x\n</tls-crypt>\nmanagement 127.0.0.1 7505\n": {4},
	}
	for in, want := range cases {
		got := Check(in)
		if len(got) != len(want) {
			t.Errorf("%q: got %v, want lines %v", in, got, want)
			continue
		}
		for i := range want {
			if got[i].Line != want[i] {
				t.Errorf("%q: got %v, want lines %v", in, got, want)
			}
		}
	}
	if v := Check("up /x\n"); v[0].String() != "line 1: up (runs a program)" {
		t.Fatalf("string: %q", v[0].String())
	}
}
