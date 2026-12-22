package org.mobileagent.v2.app.execution

data class BuiltSshCommand(val argv: List<String>, val printableSummary: String)

class SshTmuxCommandBuilder(private val prefix: String) {
    fun build(host: ApprovedHostConfig, intent: ExecutionIntent, resolvedWorkingDirectory: String): BuiltSshCommand {
        require(prefix.startsWith('/') && safeToken(prefix)) { "invalid SSH prefix" }
        require(intent.surface == ExecutionSurface.REMOTE_HOST) { "SSH command requires remote surface" }
        require(safeToken(host.endpoint) && !host.endpoint.startsWith("-") && host.endpoint.none { it.isWhitespace() }) { "invalid endpoint" }
        require(host.port in 1..65535) { "invalid port" }
        require(intent.endpoint == host.endpoint && intent.port == host.port) { "approved endpoint mismatch" }
        require(safeToken(host.account) && !host.account.startsWith("-") && host.account.none { it.isWhitespace() }) { "invalid account" }
        require(safeToken(intent.jobId) && intent.jobId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "invalid job id" }
        require(safeToken(resolvedWorkingDirectory) && resolvedWorkingDirectory.startsWith('/')) { "invalid working directory" }
        require(host.sshKeyPath.startsWith('/') && safeToken(host.sshKeyPath)) { "invalid credential configuration" }
        require(host.hostKeyPin.matches(Regex("[A-Za-z0-9:+/_=-]{1,256}"))) { "invalid host pin" }
        require(safeToken(intent.workspaceId) && !intent.workspaceId.startsWith("-") &&
            safeToken(intent.templateId) && !intent.templateId.startsWith("-")) { "invalid task identity" }
        val pinAlias = host.hostKeyPin.toByteArray(Charsets.UTF_8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val session = "mars-${intent.jobId}"
        require(intent.arguments.all { safeToken(it) && !it.startsWith("-") }) { "invalid task arguments" }
        val remoteCommand = "exec mars-job submit --job ${shellQuote(intent.jobId)} --workspace ${shellQuote(intent.workspaceId)} --cwd ${shellQuote(resolvedWorkingDirectory)} --template ${shellQuote(intent.templateId)} --timeout ${intent.timeoutSeconds} --args ${intent.arguments.joinToString(" ", transform = ::shellQuote)} -- tmux new-session -A -s ${shellQuote(session)}"
        val argv = listOf(
            "$prefix/bin/ssh", "-F", "$prefix/etc/mars/ssh_config", "-T", "-p", host.port.toString(),
            "-i", host.sshKeyPath,
            "-o", "BatchMode=yes",
            "-o", "StrictHostKeyChecking=yes",
            "-o", "UserKnownHostsFile=$prefix/etc/mars/known_hosts",
            "-o", "HostKeyAlias=mars-pin-$pinAlias",
            "-o", "IdentitiesOnly=yes",
            "-o", "PasswordAuthentication=no",
            "-o", "KbdInteractiveAuthentication=no",
            "-o", "GSSAPIAuthentication=no",
            "-o", "ForwardAgent=no",
            "-o", "ForwardX11=no",
            "-o", "ClearAllForwardings=yes",
            "-o", "PermitLocalCommand=no",
            "-o", "ProxyCommand=none",
            "-o", "ProxyJump=none",
            "-o", "ControlMaster=no",
            "-o", "ControlPath=none",
            "-o", "ControlPersist=no",
            "-o", "ConnectTimeout=15",
            "-o", "HostKeyAlgorithms=ssh-ed25519",
            "-o", "UpdateHostKeys=no",
            "-o", "LogLevel=ERROR",
            "${host.account}@${host.endpoint}", remoteCommand,
        )
        return BuiltSshCommand(argv, "ssh -T ${host.account}@${host.endpoint} job=$session key=[REDACTED]")
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun safeToken(value: String): Boolean = value.isNotEmpty() && value.none {
        it.code < 0x20 || it.code == 0x7f || it == '`' || it == ';' || it == '$' || it == '\n' || it == '\r'
    } && !value.contains("\$()")
}
