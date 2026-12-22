package com.tamimarafat.porthole.example

/** Self-contained gateway in the guest base's Perl: answers HTTP requests on IPv4 guest loopback. */
internal object GatewayScripts {
    const val PORT = 8787
    const val BINARY = "/usr/local/bin/porthole-gateway"

    private val GATEWAY =
        """
        #!/usr/bin/perl
        use IO::Socket::INET;
        $| = 1;
        ${'$'}SIG{PIPE} = "IGNORE";
        my ${'$'}listener = IO::Socket::INET->new(
            Listen => 5, ReuseAddr => 1, LocalAddr => "127.0.0.1", LocalPort => $PORT
        ) or die "listen: $!";
        print "gateway listening on 127.0.0.1:$PORT\n";
        while (my ${'$'}client = ${'$'}listener->accept) {
            while (<${'$'}client>) { last if /^\r?$/ }
            print ${'$'}client "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\n\r\nporthole-gateway\n";
            close ${'$'}client;
        }
        """.trimIndent() + "\n"

    // Workspaces created before the guest base moved to Debian are Alpine, which has no Perl.
    val INSTALL =
        "command -v perl >/dev/null || apk add --no-cache perl || exit 1\n" +
            "mkdir -p /usr/local/bin\n" +
            "cat > $BINARY <<'EOF'\n" +
            GATEWAY +
            "EOF\n" +
            "chmod +x $BINARY\n" +
            "echo \"gateway installed\"\n"

    val START = arrayOf(BINARY)
}
