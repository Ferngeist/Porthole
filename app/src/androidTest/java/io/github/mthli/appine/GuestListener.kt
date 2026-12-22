package io.github.mthli.appine

/**
 * A guest shell command that accepts one connection on [port] and runs [handler] on it. It uses the
 * guest base's Perl, since Debian ships no netcat, and prints "listening" once the port is bound.
 */
internal fun guestListener(
    port: Int,
    handler: String,
    address: String = "127.0.0.1",
): String {
    val perl =
        """
        use IO::Socket::INET;
        ${'$'}l = IO::Socket::INET->new(Listen => 1, ReuseAddr => 1, LocalAddr => "$address", LocalPort => $port) or die;
        ${'$'}| = 1;
        print "listening\n";
        ${'$'}c = ${'$'}l->accept;
        close ${'$'}l;
        open(STDIN, "<&", ${'$'}c);
        open(STDOUT, ">&", ${'$'}c);
        exec @ARGV;
        """.trimIndent()
    return "/usr/bin/perl -e '$perl' $handler"
}
