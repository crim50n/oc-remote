package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalServerChannel

/** Single command contract shared by service dispatch and the manual clipboard fallback. */
object LocalRuntimeCommands {
    const val HOME = "/data/data/com.termux/files/home"
    const val BASH = "/data/data/com.termux/files/usr/bin/bash"
    internal const val CAT = "/data/data/com.termux/files/usr/bin/cat"
    const val CONTROL = "$HOME/opencode-local/runtime.sh"
    const val SETUP_URL = "https://raw.githubusercontent.com/crim50n/oc-remote/master/scripts/opencode-local-runtime.sh"
    const val SETUP_DIGEST_URL = "https://raw.githubusercontent.com/crim50n/oc-remote/master/scripts/opencode-local-runtime.sha256"
    val statusArguments: List<String> = listOf("status", "--json")

    fun quote(value: String): String {
        require('\u0000' !in value) { "NUL is not a command argument" }
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    /** Mutable master is explicit: both downloads must agree before any downloaded code runs. */
    fun setup(channel: LocalServerChannel): String {
        return bootstrap(listOf("install", "--channel", channel.argument))
    }

    /** Explicitly confirmed refresh downloads and verifies the published controller. */
    fun refreshController(): String = bootstrap(listOf("upgrade-control"))

    private fun bootstrap(arguments: List<String>): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(arguments.all { it.matches(Regex("[a-z0-9-]+")) })
        val args = arguments.joinToString(" ")
        val body = """
            set -euo pipefail
            work=${'$'}(mktemp -d)
            trap 'rm -rf -- "${'$'}work"' EXIT
            trap 'exit 130' INT
            trap 'exit 143' TERM
            revision=${'$'}(date +%s)
            curl -fsSL -H 'Cache-Control: no-cache' -H 'Pragma: no-cache' "${SETUP_URL}?ts=${'$'}revision" -o "${'$'}work/opencode-local-runtime.sh"
            curl -fsSL -H 'Cache-Control: no-cache' -H 'Pragma: no-cache' "${SETUP_DIGEST_URL}?ts=${'$'}revision" -o "${'$'}work/opencode-local-runtime.sha256"
            checksum=${'$'}(< "${'$'}work/opencode-local-runtime.sha256")
            [[ "${'$'}checksum" =~ ^[0-9a-fA-F]{64}[[:space:]][[:space:]]opencode-local-runtime\.sh${'$'} ]]
            (cd -- "${'$'}work" && sha256sum -c opencode-local-runtime.sha256)
            bash "${'$'}work/opencode-local-runtime.sh" $args
        """.trimIndent()
        return "bash -c " + quote(body)
    }

    fun maintenanceArguments(action: LocalRuntimeMaintenance, channel: LocalServerChannel): List<String> {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(action != LocalRuntimeMaintenance.INSTALL && action != LocalRuntimeMaintenance.REFRESH_CONTROL)
        return if (action == LocalRuntimeMaintenance.UPDATE) listOf("update", "--expected-channel", channel.argument)
        else {
            require(action == LocalRuntimeMaintenance.UPGRADE_V2 && channel == LocalServerChannel.V2)
            // Old controllers must reject this command, never silently create a separate profile.
            listOf("upgrade-v2", "--expected-channel", "v1", "--yes")
        }
    }

    fun maintenance(action: LocalRuntimeMaintenance, channel: LocalServerChannel): String =
        if (action == LocalRuntimeMaintenance.INSTALL) setup(channel)
        else (listOf(BASH, CONTROL) + maintenanceArguments(action, channel)).joinToString(" ", transform = ::quote)

    fun status(): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        return listOf(BASH, "--noprofile", "--norc", "-c", discoveryScript()).joinToString(" ", transform = ::quote)
    }

    /** Runs in Termux via RUN_COMMAND; never sources legacy setup/start/env or downloads code. */
    internal fun discoveryScript(): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        return """
            set -euo pipefail
            control="${'$'}HOME/opencode-local/runtime.sh"
            if [[ -f "${'$'}control" ]]; then exec bash --noprofile --norc "${'$'}control" status --json; fi
            source=legacy; integrity=unknown; installed=true; version=null; channel=null
            launcher=false; running=unknown
            if [[ -x "${'$'}HOME/opencode-local/start.sh" ]]; then launcher=true; fi
            if [[ -x "${'$'}HOME/opencode-local/status.sh" ]]; then
                status="${'$'}(timeout 5 bash "${'$'}HOME/opencode-local/status.sh" 2>/dev/null)" || status=""
                case "${'$'}status" in running|stopped) running="${'$'}status";; esac
            fi
            rootfs="${'$'}PREFIX/var/lib/proot-distro/installed-rootfs/opencode-debian"
            container="${'$'}PREFIX/var/lib/proot-distro/containers/opencode-debian"
            if [[ -e "${'$'}HOME/opencode-local/active" || -L "${'$'}HOME/opencode-local/active" ]]; then
                source=managed
            elif [[ ! -d "${'$'}rootfs" && ! -d "${'$'}container/rootfs" ]]; then
                if [[ ! -e "${'$'}container" && ! -L "${'$'}container" && ! -e "${'$'}HOME/opencode-local/start.sh" && ! -L "${'$'}HOME/opencode-local/start.sh" ]]; then
                    installed=false; source=missing; integrity=missing
                fi
            elif command -v proot-distro >/dev/null; then
                raw="${'$'}(proot-distro login opencode-debian -- /bin/bash --noprofile --norc -c '
                    set -euo pipefail
                    binary=""
                    for p in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do
                        if [[ -x "${'$'}p" ]]; then binary="${'$'}p"; break; fi
                    done
                    if [[ -z "${'$'}binary" ]]; then binary="${'$'}(command -v opencode || true)"; fi
                    if [[ -z "${'$'}binary" ]]; then printf "OC_REMOTE_BINARY_MISSING\\n"; exit; fi
                    p=${'$'}(mktemp -d); trap '\''rm -rf -- "${'$'}p"'\'' EXIT
                    export HOME="${'$'}p" XDG_DATA_HOME="${'$'}p/data" XDG_CONFIG_HOME="${'$'}p/config"
                    export XDG_STATE_HOME="${'$'}p/state" XDG_CACHE_HOME="${'$'}p/cache" TMPDIR="${'$'}p/tmp"
                    mkdir -p "${'$'}TMPDIR"; cd "${'$'}p"
                    unset OPENCODE_CONFIG OPENCODE_CONFIG_DIR OPENCODE_CONFIG_CONTENT OPENCODE_BIN_PATH OPENCODE_TEST_HOME
                    export OPENCODE_DISABLE_AUTOUPDATE=true
                    timeout 20 "${'$'}binary" --version
                ' 2>/dev/null)" || raw=""
                raw="${'$'}{raw//${'$'}'\r'/}"
                if [[ "${'$'}raw" =~ ^(opencode[[:space:]]+)?v?((1|2)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*))${'$'} ]]; then
                    version="\"${'$'}{BASH_REMATCH[2]}\""; channel="\"v${'$'}{BASH_REMATCH[3]}\""; integrity=ok
                fi
                # A rootfs without a usable binary is incomplete, not permission to overwrite it.
            fi
            available="${'$'}(df -Pk "${'$'}HOME" 2>/dev/null | awk 'NR == 2 && ${'$'}4 ~ /^[0-9]+${'$'}/ {printf "%.0f", ${'$'}4 * 1024}')" || available=""
            [[ "${'$'}available" =~ ^[0-9]+${'$'} ]] || available=null
            printf '{"schemaVersion":1,"installed":%s,"source":"%s","integrity":"%s","version":%s,"channel":%s,"busy":false,"running":"%s","controllerReady":false,"legacyLauncher":%s,"availableBytes":%s}\n' \
                "${'$'}installed" "${'$'}source" "${'$'}integrity" "${'$'}version" "${'$'}channel" "${'$'}running" "${'$'}launcher" "${'$'}available"
        """.trimIndent()
    }

    fun startAcknowledgementArguments(attemptId: String): List<String> {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(attemptId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        // The Termux command must wait for the guest server. Its result is an exit event.
        return listOf("--request-id", attemptId, "--json")
    }

    /** One literal argv path for Termux cat, not a command interpreted by a shell. */
    internal fun startAcknowledgementPath(attemptId: String): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(attemptId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        return "$HOME/opencode-local/attempts/$attemptId/acknowledged"
    }

    fun stopArguments(attemptId: String): List<String> {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(attemptId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        return listOf("stop", "--expected-request-id", attemptId)
    }

    fun startArguments(
        channel: LocalServerChannel,
        host: String,
        username: String?,
        password: String?,
        proxy: String?,
        noProxy: String?,
    ): List<String> = buildList {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        addAll(listOf("--expected-channel", channel.argument, "--hostname", host))
        if (!username.isNullOrBlank()) addAll(listOf("--server-username", username))
        if (!password.isNullOrBlank()) addAll(listOf("--server-password", password))
        if (!proxy.isNullOrBlank()) addAll(listOf("--proxy", proxy))
        val normalized = noProxy?.split(',')?.map(String::trim)?.filter(String::isNotBlank)?.joinToString(",")
            ?: LocalServerManager.DEFAULT_NO_PROXY_LIST
        if (normalized.isNotBlank()) addAll(listOf("--no-proxy", normalized))
        forEach { require('\u0000' !in it) }
    }
}
