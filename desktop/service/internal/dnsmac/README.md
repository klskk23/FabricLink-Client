# macOS DNS ownership

`Manager` is shared by the service and its short lived OpenVPN hook process.
For every OpenVPN launch the tunnel manager (`Hooks`) registers an owner with a
random launch token and adds, after the service's own options:

    --script-security 2 --dns-updown disable
    --route-up       "'<service>' dns-hook up <launch-token>"
    --route-pre-down "'<service>' dns-hook down <launch-token>"

`<service>` is the running service executable
(`/Library/FabricLink/fabriclink-service` when installed). The hook is handled
first in `main` and exits before daemon initialization. OpenVPN splits the
command itself (no shell); the commands contain only the quoted executable, the
action and the token. Arguments OpenVPN appends and pushed options are parsed
as data only. `--dns-updown disable` keeps OpenVPN 2.7's own DNS script out of
the way.

The journal and its separate lock live in
`/Library/Application Support/FabricLink/DNS`, owned by root with mode 0700;
files use mode 0600. Each DNS write first persists its original/current/desired
values, fsyncs an atomic journal replacement, then changes the system. Pending
writes and pending cache flushes survive service termination and reboot. A
failed restore retains its record for the recovery watcher or next startup.
Do not delete the journal to resolve a recovery error.

An owner is a provider launch, not a reusable connection/profile ID. Route
pre-down deactivates that launch, allowing OpenVPN soft reconnects; the process
reaper finally retires it. A late up cannot revive a retired token. If owners
overlap, the last active owner supplies each field until it leaves. A user or
other VPN changing a field causes every affected owner to relinquish it,
including across soft reconnects of those launches.

Only owned properties are restored. State and Setup search domains have
independent originals, including absent dictionaries and present empty arrays.
Force mode (`force` in `Register`) also sets every network service's manual
DNS; it saves each one before changing it, and `Empty` is used on restore only
when that service originally used automatic DNS. The service currently
registers launches without force mode (there is no such profile setting), so
only the synthetic resolver and the primary service's search domains change;
the force-mode code and its tests are kept.

`networksetup` applies preferences asynchronously: configd republishes the
entire Setup namespace and can remove transient fields, including this app's
synthetic resolver. Before a manual DNS write, the journal records the current
and predicted persistent values of the supported DNS fields (ServerAddresses,
SearchDomains and SupplementalMatchDomains). The source service's intentional
ServerAddresses change is excluded. The source dictionary's initial existence
is also retained, so a final DHCP restore does not create an empty dictionary
that did not originally exist.

Compensation starts only after a newer configd publication contains the manual
DNS value requested for that service. The read-only `fabriclink-dns-snapshot`
helper (`desktop/macos/helpers/dns_snapshot.swift`) reads the raw CFDate bit
pattern and server values in one dynamic-store snapshot; scutil's displayed
LastUpdated timestamp has insufficient precision. Darwin service deployments
require this helper beside the service executable, root-owned and not
group/other writable: `/Library/FabricLink/fabriclink-dns-snapshot`. The macOS
packaging builds and installs it; manual service builds must also supply it, or
the DNS manager does not start and connections fail. The service copies it into
the journal directory so recovery still works while an upgrade replaces the
installed files. Missing or invalid helper output fails before a new native
mutation, or retains an existing recovery record.

The journal distinguishes a prepared but definitely unissued command, a
dispatched command with unconfirmed publication, and a confirmed publication.
Prepared intents are cancelled without compensation or a claim on matching
external values. Once publication is confirmed durably, a later user DNS edit
does not block unrelated field recovery. A field is compensated only while
its value and expected dictionary structure still match the system's predicted
write; other values are preserved. Structural changes made by one compensated
field are recorded for the remaining fields in that dictionary. Each
compensation persists an attempted-write flag before mutation; a matching
external value without that evidence is not attributed to our restoration.
Known unissued failures clear the flag. A distinguishable external creation or
deletion relinquishes all owned fields in that dictionary, so final release
cannot recreate a deleted key or remove an externally created empty one. The
native pre-write check also compares dictionary existence, independently of
the field-only comparison used for long-lived ownership.

The watcher relies on recorded process identity, not UI connection status.
Recovery checks PID, kernel start time in microseconds and executable path.
When a recorded daemon is dead but its recorded OpenVPN child remains alive,
recovery releases the journal lock, sends SIGINT to that verified child, waits
five seconds, then sends SIGKILL only after rechecking identity and waits two
more seconds. It reopens the journal and confirms exit before retiring the
owner. Uncertain identities and failed stops retain ownership and report an
error. Connecting owners and other VPN programs are not selected by name.

The in-process semaphore, cross-process flock and system commands share a
15-second transaction deadline. Individual commands have a five-second limit.
The service runs `Recover` at start and every five seconds (the watcher) and
releases its owners on stop, after the tunnel has stopped.
Stable watcher passes do not rewrite the journal. OpenVPN disconnect signals
process completion after DNS cleanup or a durable retry record, before waiting
for parser callbacks that may themselves be waiting on disconnect.

Tests in this package use only injected memory storage, fake processes and fake
command runners; `go test ./internal/dnsmac` is safe on a host (also on Linux;
the native backend builds only on darwin). The tunnel package tests the launch
hook ordering with a fake. Real scutil/networksetup mutations and
process-termination integration tests belong in an isolated test VM. The mock
tests do not require the snapshot helper. Native validation of this
publication/compensation implementation remains a separate acceptance step;
passing the mocks does not establish that it has passed in the VM.

Limits to retain when assessing recovery:

- A crash after persisting the dispatched phase but before actually issuing
  networksetup cannot prove that an asynchronous publication is still pending.
  An unobserved publication times out conservatively and retains the journal;
  it is not reported as recovered or discarded on elapsed time. Likewise,
  external changes before publication has been confirmed can require manual
  diagnosis. Do not delete these records to make a health check pass.

- A crash between creating a process and persisting its initial Bind can leave
  a child without recorded identity. No DNS hook may write DNS without first
  binding its process and verifying its daemon. Bind failures abort startup.
  Recovery never guesses ownership of an unrecorded process.
- Force mode addresses network services by their system names. Renaming services
  or changing macOS Network Locations during a tunnel requires additional
  integration validation; a failed service lookup leaves its restore journal.
- Owners registered without a process follow the daemon lifetime; there is no
  separate interface/process reclamation for them.
- Changes from another program that exactly equal this program's last value
  cannot be distinguished from retained ownership by value comparison.
