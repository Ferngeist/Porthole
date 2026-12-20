package com.tamimarafat.porthole.example

/** Self-contained gateway: busybox nc serves one request per connection on IPv4 guest loopback. */
internal object GatewayScripts {
    const val PORT = 8787
    const val BINARY = "/usr/local/bin/porthole-gateway"

    private const val GATEWAY =
        "#!/bin/sh\n" +
            "echo \"gateway listening on 127.0.0.1:8787\"\n" +
            "while true; do\n" +
            "  /bin/busybox nc -l -p 8787 -s 127.0.0.1 -e /bin/sh -c " +
            "'printf \"HTTP/1.0 200 OK\\r\\nContent-Type: text/plain\\r\\n\\r\\nporthole-gateway\\n\"; sleep 1'\n" +
            "done\n"

    val INSTALL =
        "mkdir -p /usr/local/bin\n" +
            "cat > $BINARY <<'EOF'\n" +
            GATEWAY +
            "EOF\n" +
            "chmod +x $BINARY\n" +
            "echo \"gateway installed\"\n"

    val START = arrayOf(BINARY)
}
