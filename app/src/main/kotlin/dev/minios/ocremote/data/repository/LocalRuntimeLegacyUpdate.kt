package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel

/** Verified binary replacement, including an explicitly confirmed one-way V1 to V2 upgrade. */
internal object LocalRuntimeLegacyUpdate {
    fun command(channel: LocalServerChannel, expectedVersion: String, port: Int = 4096,
        verifyOnly: Boolean = false, upgradeToV2: Boolean = false): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(expectedVersion.matches(Regex("[12]\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")))
        require(LocalServerChannel.fromVersion(expectedVersion) == channel)
        require(!upgradeToV2 || channel == LocalServerChannel.V1)
        val target = if (upgradeToV2) LocalServerChannel.V2 else channel
        val installerUrl = if (target == LocalServerChannel.V1)
            "https://opencode.ai/install" else "https://opencode.ai/v2/install"
        return """
            # OC_REMOTE_LEGACY_UPDATE
            set -uo pipefail
            umask 077
            fail() { printf '{"result":"failed","reason":"%s"}\n' "${'$'}1"; exit 0; }
            expected=${LocalRuntimeCommands.quote(expectedVersion)}
            work=''; keep_stage=0
            guest() {
                proot-distro login --bind "${'$'}work:/oc-remote-update" opencode-debian -- /bin/bash --noprofile --norc \
                    -c ${LocalRuntimeCommands.quote(guestCommand)} oc-remote-update "${'$'}@" 2>/dev/null
            }
            cleanup() {
                if [[ -n "${'$'}work" ]]; then
                    if [[ "${'$'}keep_stage" == 0 && -f "${'$'}work/stage" ]]; then guest cleanup >/dev/null 2>&1 || true; fi
                    rm -rf -- "${'$'}work"
                fi
            }
            trap cleanup EXIT
            trap 'exit 130' INT
            trap 'exit 143' TERM
            for tool in flock proot-distro; do
                command -v "${'$'}tool" >/dev/null || fail tools
            done
            [[ "${'$'}(uname -m)" == aarch64 ]] || fail tools
            control_unchanged() {
                [[ ! -e "${'$'}HOME/opencode-local/runtime.sh" && ! -L "${'$'}HOME/opencode-local/runtime.sh" &&
                   ! -e "${'$'}HOME/opencode-local/active" && ! -L "${'$'}HOME/opencode-local/active" ]]
            }
            control_unchanged || fail changed
            mkdir -p "${'$'}HOME/opencode-local" || fail tools
            exec 9>"${'$'}HOME/opencode-local/lifecycle.lock" || fail tools
            flock -n 9 || fail busy
            work=${'$'}(mktemp -d) || fail tools
            guest inspect "${'$'}expected" || fail changed
            # Both V1 and V2 use the official installation script in a private HOME.
            # The live binary is untouched until the fresh candidate passes version/identity checks.
            guest install '$installerUrl' >/dev/null || fail download
            version=${'$'}(cat "${'$'}work/version") || fail verify
            [[ "${'$'}version" =~ ^${target.major}\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)${'$'} ]] || fail verify
            newest=${'$'}(printf '%s\n%s\n' "${'$'}expected" "${'$'}version" | LC_ALL=C sort -V | tail -n 1) || fail verify
            if [[ "${'$'}newest" == "${'$'}expected" ]]; then
                printf '{"result":"unchanged","version":"%s"}\n' "${'$'}expected"; exit 0
            fi
            guest prepare "${'$'}version" || fail verify
            control_unchanged || fail changed
            ${if (verifyOnly) """printf '{"result":"ready","version":"%s"}\n' "${'$'}version"; exit 0""" else ""}
            # Staging and isolated version validation finish before touching the running server.
            state=${'$'}(
                ${LocalRuntimeLegacy.process(stop = true, port = port)}
            ) || fail process
            case "${'$'}state" in
                stopped) ;;
                ambiguous) fail ambiguous;;
                occupied) fail port;;
                timeout) fail timeout;;
                *) fail process;;
            esac
            control_unchanged || fail changed
            # Retain the rollback copy if the host command is interrupted during commit.
            keep_stage=1
            guest commit "${'$'}version" || fail verify
            keep_stage=0
            printf '{"result":"updated","version":"%s"}\n' "${'$'}version"
        """.trimIndent()
    }

    private val guestCommand = """
        set -uo pipefail
        base=/oc-remote-update
        export HOME=/root
        export PATH="/usr/local/bin:/usr/bin:/bin:/root/.opencode/bin:/root/.local/bin:${'$'}PATH"
        find_binary() {
            binary=''
            for entry in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do
                if [[ -x "${'$'}entry" ]]; then binary="${'$'}entry"; break; fi
            done
            if [[ -z "${'$'}binary" ]]; then binary=${'$'}(command -v opencode) || return 1; fi
            resolved=${'$'}(readlink -f "${'$'}binary") || return 1
            [[ -f "${'$'}resolved" && "${'$'}binary" != *${'$'}'\n'* && "${'$'}resolved" != *${'$'}'\n'* ]] || return 1
            fingerprint=${'$'}(sha256sum "${'$'}resolved") || return 1
            fingerprint="${'$'}{fingerprint%% *}"
        }
        probe() (
            probe_home=${'$'}(mktemp -d) || exit 1
            trap 'rm -rf -- "${'$'}probe_home"' EXIT
            export HOME="${'$'}probe_home" XDG_DATA_HOME="${'$'}probe_home/data" XDG_CONFIG_HOME="${'$'}probe_home/config"
            export XDG_STATE_HOME="${'$'}probe_home/state" XDG_CACHE_HOME="${'$'}probe_home/cache" TMPDIR="${'$'}probe_home/tmp"
            unset OPENCODE_CONFIG OPENCODE_CONFIG_DIR OPENCODE_CONFIG_CONTENT OPENCODE_BIN_PATH OPENCODE_TEST_HOME
            export OPENCODE_DISABLE_AUTOUPDATE=true
            mkdir -p "${'$'}TMPDIR" && cd "${'$'}probe_home" || exit 1
            raw=${'$'}(timeout 20 "${'$'}1" --version) || exit 1
            raw="${'$'}{raw//${'$'}'\r'/}"
            [[ "${'$'}raw" =~ ^(opencode[[:space:]]+)?v?((1|2)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*))${'$'} ]] || exit 1
            printf '%s\n' "${'$'}{BASH_REMATCH[2]}"
        )
        same_installation() {
            local -a identity=()
            mapfile -t identity <"${'$'}base/identity" || return 1
            [[ "${'$'}{#identity[@]}" == 3 ]] || return 1
            find_binary || return 1
            [[ "${'$'}binary" == "${'$'}{identity[0]}" && "${'$'}resolved" == "${'$'}{identity[1]}" &&
               "${'$'}fingerprint" == "${'$'}{identity[2]}" ]]
        }
        read_stage() {
            IFS= read -r stage <"${'$'}base/stage" || return 1
            local -a identity=()
            mapfile -t identity <"${'$'}base/identity" || return 1
            [[ "${'$'}{#identity[@]}" == 3 &&
               "${'$'}stage" == "${'$'}{identity[1]%/*}/.ocremote-update."* && -d "${'$'}stage" ]]
        }
        case "${'$'}1" in
            inspect)
                find_binary || exit 1
                [[ "${'$'}(probe "${'$'}binary")" == "${'$'}2" ]] || exit 1
                printf '%s\n%s\n%s\n' "${'$'}binary" "${'$'}resolved" "${'$'}fingerprint" >"${'$'}base/identity" || exit 1
                ;;
            install)
                same_installation || exit 1
                url="${'$'}2"
                case "${'$'}url" in
                    https://opencode.ai/install|https://opencode.ai/v2/install) ;;
                    *) exit 1 ;;
                esac
                install_home="${'$'}base/official-home"
                mkdir -p "${'$'}install_home/.cache/tmp" || exit 1
                export HOME="${'$'}install_home"
                export XDG_DATA_HOME="${'$'}HOME/.local/share" XDG_CONFIG_HOME="${'$'}HOME/.config"
                export XDG_STATE_HOME="${'$'}HOME/.local/state" XDG_CACHE_HOME="${'$'}HOME/.cache"
                export TMPDIR="${'$'}HOME/.cache/tmp"
                export PATH="/usr/bin:/bin"
                unset VERSION OPENCODE_CONFIG OPENCODE_CONFIG_DIR OPENCODE_CONFIG_CONTENT
                unset OPENCODE_BIN_PATH OPENCODE_TEST_HOME
                cd "${'$'}HOME" || exit 1
                curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https'                     --connect-timeout 15 --max-time 60 "${'$'}url" -o "${'$'}base/official-install.sh" || exit 1
                [[ -s "${'$'}base/official-install.sh" ]] || exit 1
                bash -n "${'$'}base/official-install.sh" || exit 1
                bash "${'$'}base/official-install.sh" --no-modify-path || exit 1
                [[ -x "${'$'}HOME/.opencode/bin/opencode" ]] || exit 1
                cp "${'$'}HOME/.opencode/bin/opencode" "${'$'}base/opencode" || exit 1
                chmod 700 "${'$'}base/opencode" || exit 1
                probe "${'$'}base/opencode" > "${'$'}base/version" || exit 1
                ;;
            prepare)
                same_installation || exit 1
                [[ "${'$'}(probe "${'$'}base/opencode")" == "${'$'}2" ]] || exit 1
                stage=${'$'}(mktemp -d "${'$'}{resolved%/*}/.ocremote-update.XXXXXX") || exit 1
                printf '%s\n' "${'$'}stage" >"${'$'}base/stage" || exit 1
                cp "${'$'}base/opencode" "${'$'}stage/opencode" && chmod 755 "${'$'}stage/opencode" || exit 1
                cp -p "${'$'}resolved" "${'$'}stage/previous" || exit 1
                ;;
            commit)
                same_installation && read_stage || exit 1
                candidate=${'$'}(sha256sum "${'$'}base/opencode") || exit 1
                staged=${'$'}(sha256sum "${'$'}stage/opencode") || exit 1
                [[ "${'$'}{candidate%% *}" == "${'$'}{staged%% *}" ]] || exit 1
                # Replace the resolved file, retaining the path and symlinks used by older clients.
                mv -f "${'$'}stage/opencode" "${'$'}resolved" || exit 1
                if [[ "${'$'}(probe "${'$'}binary")" != "${'$'}2" ]]; then
                    actual=${'$'}(sha256sum "${'$'}resolved") || exit 1
                    if [[ "${'$'}{actual%% *}" == "${'$'}{candidate%% *}" ]]; then mv -f "${'$'}stage/previous" "${'$'}resolved" || exit 1; fi
                    exit 1
                fi
                ;;
            cleanup)
                read_stage || exit 1
                rm -rf -- "${'$'}stage" || exit 1
                ;;
            *) exit 1;;
        esac
    """.trimIndent()
}

