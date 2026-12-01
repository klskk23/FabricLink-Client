package dnsmac

const (
	// resolverService is the synthetic network service ID whose State/Setup
	// DNS dictionaries carry the VPN resolver.
	resolverService = "fabriclink"
	// serviceBinary is the installed service executable; hooks re-run it.
	serviceBinary = "fabriclink-service"
	// snapshotBinary is the read-only helper installed beside serviceBinary.
	snapshotBinary = "fabriclink-dns-snapshot"
	// hookCommand is the service subcommand OpenVPN runs for DNS hooks.
	hookCommand = "dns-hook"
)
