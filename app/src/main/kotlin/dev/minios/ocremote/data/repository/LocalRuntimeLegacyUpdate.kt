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
        val packageName = if (target == LocalServerChannel.V1) "opencode-ai" else "@opencode/cli"
        val binaryPackage = if (target == LocalServerChannel.V1) "opencode-linux-arm64" else "@opencode/cli-linux-arm64"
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
            for tool in curl jq tar sha512sum sha256sum base64 od flock proot-distro; do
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
            # Resolve from the CLI package, not an unconstrained latest tag or a different major.
            curl --proto '=https' --proto-redir '=https' -fsSL --compressed --connect-timeout 15 --max-time 45 \
                --max-filesize 25000000 -H 'Accept: application/vnd.npm.install-v1+json' \
                'https://registry.npmjs.org/$packageName' -o "${'$'}work/versions.json" 2>/dev/null || fail download
            version=${'$'}(jq -er --arg major '${target.major}' '
                .versions | to_entries |
                map(select(.key | test("^" + ${'$'}major + "\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)${'$'}"))) |
                max_by(.key | split(".") | map([length, .])) | .key
                ' "${'$'}work/versions.json" 2>/dev/null) || fail verify
            [[ "${'$'}version" =~ ^${target.major}\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)${'$'} ]] || fail verify
            newest=${'$'}(printf '%s\n%s\n' "${'$'}expected" "${'$'}version" | LC_ALL=C sort -V | tail -n 1) || fail verify
            if [[ "${'$'}newest" == "${'$'}expected" ]]; then
                printf '{"result":"unchanged","version":"%s"}\n' "${'$'}expected"; exit 0
            fi
            jq -e --arg version "${'$'}version" --arg package '$binaryPackage' \
                '.versions[${'$'}version].optionalDependencies[${'$'}package] == ${'$'}version' "${'$'}work/versions.json" >/dev/null 2>&1 || fail verify
            curl --proto '=https' --proto-redir '=https' -fsSL --connect-timeout 15 --max-time 45 \
                --max-filesize 1000000 'https://registry.npmjs.org/$binaryPackage/'"${'$'}version" \
                -o "${'$'}work/package.json" 2>/dev/null || fail download
            jq -e --arg version "${'$'}version" --arg package '$binaryPackage' \
                '.name == ${'$'}package and .version == ${'$'}version' "${'$'}work/package.json" >/dev/null 2>&1 || fail verify
            url=${'$'}(jq -er '.dist.tarball' "${'$'}work/package.json") || fail verify
            [[ "${'$'}url" == 'https://registry.npmjs.org/$binaryPackage/-/${binaryPackage.substringAfterLast('/')}-'"${'$'}version"'.tgz' ]] || fail verify
            integrity=${'$'}(jq -er '.dist.integrity' "${'$'}work/package.json") || fail verify
            [[ "${'$'}integrity" =~ ^sha512-[A-Za-z0-9+/]+={0,2}${'$'} ]] || fail verify
            digest=${'$'}(printf '%s' "${'$'}{integrity#sha512-}" | base64 -d | od -An -v -tx1 | tr -d ' \n') || fail verify
            [[ "${'$'}digest" =~ ^[0-9a-f]{128}${'$'} ]] || fail verify
            curl --proto '=https' --proto-redir '=https' -fsSL --connect-timeout 15 --max-time 150 \
                --max-filesize 300000000 "${'$'}url" -o "${'$'}work/package.tgz" 2>/dev/null || fail download
            actual=${'$'}(sha512sum "${'$'}work/package.tgz") || fail verify
            [[ "${'$'}{actual%% *}" == "${'$'}digest" ]] || fail verify
            # Stream only this member: archive paths, links and install scripts are never extracted/run.
            [[ "${'$'}(tar -tzf "${'$'}work/package.tgz" 2>/dev/null | awk '${'$'}0 == "package/bin/opencode" {n++} END {print n+0}')" == 1 ]] || fail verify
            tar -xOzf "${'$'}work/package.tgz" package/bin/opencode >"${'$'}work/opencode" 2>/dev/null || fail verify
            [[ "${'$'}(od -An -N4 -tx1 "${'$'}work/opencode" | tr -d ' \n')" == 7f454c46 ]] || fail verify
            chmod 700 "${'$'}work/opencode" || fail verify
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

