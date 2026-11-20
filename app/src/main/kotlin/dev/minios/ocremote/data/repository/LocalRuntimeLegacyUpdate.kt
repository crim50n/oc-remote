package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel

/** The official installer is the sole writer of the OpenCode binary.
 * Legacy Termux bridges require a JSON result and an exact-version preflight. */
internal object LocalRuntimeLegacyUpdate {
    fun command(channel: LocalServerChannel, expectedVersion: String, upgradeToV2: Boolean = false): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(expectedVersion.matches(Regex("[12]\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")))
        require(LocalServerChannel.fromVersion(expectedVersion) == channel)
        require(!upgradeToV2 || channel == LocalServerChannel.V1)
        val target = if (upgradeToV2) LocalServerChannel.V2 else channel
        val installerUrl = if (target == LocalServerChannel.V1)
            "https://opencode.ai/install" else "https://opencode.ai/v2/install"
        // No staging HOME or binary copying; the user profile is the real Debian HOME.
        val guestCommand = """
            set -uo pipefail
            export HOME=/root
            export PATH="/root/.opencode/bin:/usr/local/bin:/usr/bin:/bin:${'$'}PATH"
            unset VERSION OPENCODE_CONFIG OPENCODE_CONFIG_DIR OPENCODE_CONFIG_CONTENT
            unset OPENCODE_BIN_PATH OPENCODE_TEST_HOME
            cd "${'$'}HOME" || exit 13
            binary="${'$'}HOME/.opencode/bin/opencode"
            [[ -x "${'$'}binary" ]] || exit 13
            before=${'$'}(timeout 20 "${'$'}binary" --version 2>/dev/null) || exit 13
            before="${'$'}{before##* }"; before="${'$'}{before#v}"
            [[ "${'$'}before" == ${LocalRuntimeCommands.quote(expectedVersion)} ]] || exit 13
            curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
                --connect-timeout 15 --max-time 60 ${LocalRuntimeCommands.quote(installerUrl)} |
                bash -s -- --no-modify-path >/dev/null 2>&1 || exit 14
            [[ -x "${'$'}binary" ]] || exit 15
            after=${'$'}(timeout 20 "${'$'}binary" --version 2>/dev/null) || exit 15
            after="${'$'}{after##* }"; after="${'$'}{after#v}"
            [[ "${'$'}after" =~ ^${target.major}\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)${'$'} ]] || exit 15
            printf '%s\n' "${'$'}after"
        """.trimIndent()
        return """
            # OC_REMOTE_LEGACY_UPDATE
            set -uo pipefail
            umask 077
            fail() { printf '{"result":"failed","reason":"%s"}\n' "${'$'}1"; exit 0; }
            for tool in flock proot-distro; do command -v "${'$'}tool" >/dev/null || fail tools; done
            [[ "${'$'}(uname -m)" == aarch64 ]] || fail tools
            [[ ! -e "${'$'}HOME/opencode-local/runtime.sh" && ! -L "${'$'}HOME/opencode-local/runtime.sh" &&
               ! -e "${'$'}HOME/opencode-local/active" && ! -L "${'$'}HOME/opencode-local/active" ]] || fail changed
            mkdir -p "${'$'}HOME/opencode-local" || fail tools
            exec 9>"${'$'}HOME/opencode-local/lifecycle.lock" || fail tools
            flock -n 9 || fail busy
            output=${'$'}(proot-distro login opencode-debian -- /bin/bash --noprofile --norc \
                -c ${LocalRuntimeCommands.quote(guestCommand)} 2>/dev/null)
            rc=${'$'}?
            case "${'$'}rc" in
                0) ;;
                13) fail changed ;;
                14) fail download ;;
                15) fail verify ;;
                *) fail tools ;;
            esac
            [[ "${'$'}output" =~ ^${target.major}\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)${'$'} ]] || fail verify
            if [[ "${'$'}output" == ${LocalRuntimeCommands.quote(expectedVersion)} ]]; then
                printf '{"result":"unchanged","version":"%s"}\n' "${'$'}output"
            else
                printf '{"result":"updated","version":"%s"}\n' "${'$'}output"
            fi
        """.trimIndent()
    }
}
