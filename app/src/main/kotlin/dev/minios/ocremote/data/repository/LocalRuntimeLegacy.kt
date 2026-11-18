package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class LocalRuntimeActionFailure { PORT_IN_USE, AUTHENTICATION, NOT_READY, PROCESS_UNAVAILABLE, AMBIGUOUS_PROCESS, TIMEOUT, START_FAILED, UPDATE_FAILED, INSTALLATION_CHANGED }
internal class LocalRuntimeActionException(
    val reason: LocalRuntimeActionFailure,
    val issue: LocalRuntimeIssue = LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS, when (reason) {
        LocalRuntimeActionFailure.PORT_IN_USE -> LocalRuntimeIssueReason.PORT_IN_USE
        LocalRuntimeActionFailure.AUTHENTICATION -> LocalRuntimeIssueReason.AUTHENTICATION
        LocalRuntimeActionFailure.NOT_READY -> LocalRuntimeIssueReason.NOT_READY
        LocalRuntimeActionFailure.PROCESS_UNAVAILABLE -> LocalRuntimeIssueReason.PROCESS_UNAVAILABLE
        LocalRuntimeActionFailure.AMBIGUOUS_PROCESS -> LocalRuntimeIssueReason.AMBIGUOUS_PROCESS
        LocalRuntimeActionFailure.TIMEOUT -> LocalRuntimeIssueReason.TIMEOUT
        LocalRuntimeActionFailure.INSTALLATION_CHANGED -> LocalRuntimeIssueReason.CONFIGURATION_CHANGED
        LocalRuntimeActionFailure.START_FAILED, LocalRuntimeActionFailure.UPDATE_FAILED -> LocalRuntimeIssueReason.UNKNOWN
    }),
) : Exception(issue.diagnostic())

/** Commands for an existing installation. No downloads, repair, profile migration or installed controller. */
internal object LocalRuntimeLegacy {
    private fun processFunctions(port: Int): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(port in 1..65535)
        return """
            target_port=$port
            read_identity() {
                local stat
                IFS= read -r stat 2>/dev/null < "/proc/${'$'}1/stat" || return 1
                stat="${'$'}{stat##*) }"
                local -a fields
                read -ra fields <<< "${'$'}stat"
                [[ ${'$'}{#fields[@]} -ge 20 ]] || return 1
                [[ "${'$'}{fields[0]}" != Z ]] || return 2
                identity_ticks="${'$'}{fields[19]}"
            }
            listener_matches() {
                local pid="${'$'}1" fd link table line local_address state inode rest target_hex
                local sockets=' ' readable=0 listening=0
                printf -v target_hex '%04X' "${'$'}target_port"
                for fd in /proc/"${'$'}pid"/fd/*; do
                    link=${'$'}(readlink "${'$'}fd" 2>/dev/null) || continue
                    if [[ "${'$'}link" =~ ^socket:\[([0-9]+)\]${'$'} ]]; then sockets+="${'$'}{BASH_REMATCH[1]} "; fi
                done
                for table in /proc/"${'$'}pid"/net/tcp /proc/"${'$'}pid"/net/tcp6; do
                    [[ -r "${'$'}table" ]] || continue
                    while read -r line local_address rest state rest rest rest rest rest inode rest; do
                        [[ "${'$'}state" == 0A && "${'$'}sockets" == *" ${'$'}inode "* ]] || continue
                        listening=1
                        case "${'$'}local_address" in
                            0100007F:${'$'}target_hex|00000000:${'$'}target_hex|00000000000000000000000000000000:${'$'}target_hex|00000000000000000000000001000000:${'$'}target_hex) return 0;;
                        esac
                    done 2>/dev/null < "${'$'}table" && readable=1
                done
                [[ "${'$'}readable" == 1 && "${'$'}listening" == 1 ]] && return 2
                return 1
            }
            inspect_process() {
                process_state=stopped
                target_pid=''; target_ticks=''; target_hash=''; target_exe=''; target_mapping=''
                local entry root exe owner pid program index port host arg hash unknown=0 count=0 listener identity_status
                local tracer tracer_exe proot_exe mapping address perms offset device inode mapped mapped_path tracer_ticks
                local -a roots=() args=()
                for entry in "${'$'}PREFIX/var/lib/proot-distro/installed-rootfs/opencode-debian" "${'$'}PREFIX/var/lib/proot-distro/containers/opencode-debian/rootfs"; do
                    [[ -d "${'$'}entry" ]] || continue
                    root=${'$'}(readlink -f "${'$'}entry") || continue
                    roots+=("${'$'}root")
                done
                if [[ ${'$'}{#roots[@]} == 0 ]]; then process_state=unavailable; return; fi
                for entry in /proc/[0-9]*; do
                    pid="${'$'}{entry##*/}"
                    owner=${'$'}(stat -c %u "${'$'}entry" 2>/dev/null) || continue
                    [[ "${'$'}owner" == "${'$'}UID" ]] || continue
                    args=()
                    if ! mapfile -d '' -t args 2>/dev/null < "${'$'}entry/cmdline"; then
                        [[ -d "${'$'}entry" ]] && unknown=1
                        continue
                    fi
                    [[ ${'$'}{#args[@]} -ge 2 ]] || continue
                    index=1; program="${'$'}{args[0]}"
                    case "${'$'}{program##*/}" in
                        opencode) ;;
                        python*|node|bun) [[ ${'$'}{#args[@]} -ge 3 ]] || continue; program="${'$'}{args[1]}"; index=2;;
                        *) continue;;
                    esac
                    [[ "${'$'}{program##*/}" == opencode && "${'$'}{args[index]}" == serve ]] || continue
                    exe=${'$'}(readlink "${'$'}entry/exe" 2>/dev/null) || { [[ -d "${'$'}entry" ]] && unknown=1; continue; }
                    root=''
                    for arg in "${'$'}{roots[@]}"; do
                        if [[ "${'$'}exe" == "${'$'}arg/"* ]]; then root="${'$'}arg"; break; fi
                    done
                    mapping=''
                    if [[ -z "${'$'}root" ]]; then
                        # PRoot executes its own loader; /proc/PID/exe is not the guest executable.
                        # Require the real Termux PRoot tracer AND an executable mapping in this rootfs.
                        tracer=''
                        while read -r arg owner; do
                            if [[ "${'$'}arg" == TracerPid: ]]; then tracer="${'$'}owner"; break; fi
                        done 2>/dev/null < "${'$'}entry/status"
                        [[ "${'$'}tracer" =~ ^[1-9][0-9]*${'$'} ]] || continue
                        tracer_exe=${'$'}(readlink -f "/proc/${'$'}tracer/exe" 2>/dev/null) || { unknown=1; continue; }
                        proot_exe=${'$'}(readlink -f "${'$'}PREFIX/bin/proot" 2>/dev/null) || continue
                        [[ "${'$'}tracer_exe" == "${'$'}proot_exe" ]] || continue
                        read_identity "${'$'}tracer" || { unknown=1; continue; }
                        tracer_ticks="${'$'}identity_ticks"
                        while read -r address perms offset device inode mapped; do
                            [[ "${'$'}perms" == *x* && "${'$'}inode" != 0 ]] || continue
                            mapped_path="${'$'}{mapped% (deleted)}"
                            if [[ "${'$'}index" == 1 ]]; then
                                [[ "${'$'}{mapped_path##*/}" == opencode ]] || continue
                            else
                                case "${'$'}{mapped_path##*/}" in python*|node|bun) ;; *) continue;; esac
                            fi
                            mapped_path=${'$'}(readlink -f "${'$'}mapped_path" 2>/dev/null) || continue
                            for arg in "${'$'}{roots[@]}"; do
                                if [[ "${'$'}mapped_path" == "${'$'}arg/"* ]]; then root="${'$'}arg"; break; fi
                            done
                            [[ -n "${'$'}root" ]] || continue
                            mapping="${'$'}tracer:${'$'}tracer_ticks:${'$'}address:${'$'}device:${'$'}inode:${'$'}mapped_path"
                            break
                        done 2>/dev/null < "${'$'}entry/maps" || { unknown=1; continue; }
                    fi
                    [[ -n "${'$'}root" ]] || continue
                    # An interpreter is only accepted with the actual script inside this container.
                    if [[ "${'$'}index" == 2 ]]; then
                        case "${'$'}program" in "${'$'}root/"*|/root/.opencode/bin/opencode|/root/.local/bin/opencode|/usr/local/bin/opencode) ;; *) continue;; esac
                    fi
                    port=''; host=''
                    for ((index++; index<${'$'}{#args[@]}; index++)); do
                        case "${'$'}{args[index]}" in
                            --port|-p) ((index++)); port="${'$'}{args[index]:-invalid}";;
                            --port=*) port="${'$'}{args[index]#--port=}";;
                            --hostname|--host) ((index++)); host="${'$'}{args[index]:-invalid}";;
                            --hostname=*) host="${'$'}{args[index]#--hostname=}";;
                        esac
                    done
                    [[ -z "${'$'}port" || "${'$'}port" == "${'$'}target_port" ]] || continue
                    case "${'$'}host" in ''|127.0.0.1|0.0.0.0|localhost|::1|::) ;; *) continue;; esac
                    if [[ -z "${'$'}port" || -z "${'$'}host" ]]; then
                        listener_matches "${'$'}pid"; listener=${'$'}?
                        [[ "${'$'}listener" == 2 ]] && continue
                        if [[ "${'$'}listener" != 0 ]]; then unknown=1; continue; fi
                    fi
                    read_identity "${'$'}pid"; identity_status=${'$'}?
                    if [[ "${'$'}identity_status" != 0 ]]; then
                        [[ "${'$'}identity_status" != 2 && -d "${'$'}entry" ]] && unknown=1
                        continue
                    fi
                    hash=${'$'}(sha256sum "${'$'}entry/cmdline" 2>/dev/null) || { unknown=1; continue; }
                    target_pid="${'$'}pid"; target_ticks="${'$'}identity_ticks"; target_hash="${'$'}{hash%% *}"; target_exe="${'$'}exe"
                    target_mapping="${'$'}mapping"
                    ((count++))
                done
                if [[ "${'$'}unknown" == 1 ]]; then process_state=unavailable
                elif [[ "${'$'}count" -gt 1 ]]; then process_state=ambiguous
                elif [[ "${'$'}count" == 1 ]]; then process_state=running
                fi
            }
            same_target() {
                local pid="${'$'}target_pid" ticks="${'$'}target_ticks" hash="${'$'}target_hash"
                local exe="${'$'}target_exe" mapping="${'$'}target_mapping"
                inspect_process
                [[ "${'$'}process_state" == running && "${'$'}target_pid" == "${'$'}pid" &&
                    "${'$'}target_ticks" == "${'$'}ticks" && "${'$'}target_hash" == "${'$'}hash" &&
                    "${'$'}target_exe" == "${'$'}exe" && "${'$'}target_mapping" == "${'$'}mapping" ]]
            }
        """.trimIndent()
    }

    /** Match container, executable, endpoint and PID start time; never signal a name or process group. */
    fun process(stop: Boolean, port: Int = 4096): String = """
        # OC_REMOTE_PROCESS_${if (stop) "STOP" else "CHECK"}
        set -u
        ${processFunctions(port)}
        inspect_process
        ${if (stop) """
            if [[ "${'$'}process_state" == running ]]; then
                if ! same_target || ! kill -TERM "${'$'}target_pid" 2>/dev/null; then printf 'unavailable\n'; exit 0; fi
                for ((i=0; i<100; i++)); do
                    read_identity "${'$'}target_pid"; identity_status=${'$'}?
                    if [[ "${'$'}identity_status" == 0 && "${'$'}identity_ticks" == "${'$'}target_ticks" ]]; then
                        sleep 0.1
                        continue
                    fi
                    if [[ "${'$'}identity_status" != 0 && "${'$'}identity_status" != 2 && -d "/proc/${'$'}target_pid" ]]; then
                        printf 'unavailable\n'; exit 0
                    fi
                    inspect_process
                    printf '%s\n' "${'$'}process_state"
                    exit 0
                done
                printf 'timeout\n'; exit 0
            fi
        """.trimIndent() else ""}
        if [[ "${'$'}process_state" == stopped ]] && ( : > /dev/tcp/127.0.0.1/$port ) 2>/dev/null; then process_state=occupied; fi
        printf '%s\n' "${'$'}process_state"
    """.trimIndent()

    /** RSS of the verified server only; no guest command, controller update or process signal. */
    fun memoryUsage(port: Int = 4096): String = """
        # OC_REMOTE_MEMORY_CHECK
        set -u
        ${processFunctions(port)}
        memory_bytes=null
        inspect_process
        if [[ "${'$'}process_state" == running ]]; then
            while read -r label value unit rest; do
                if [[ "${'$'}label" == VmRSS: && "${'$'}unit" == kB && "${'$'}value" =~ ^[1-9][0-9]{0,11}${'$'} ]]; then
                    memory_bytes=${'$'}((value * 1024))
                    break
                fi
            done 2>/dev/null < "/proc/${'$'}target_pid/status"
            # Recheck identity after reading: a PID may have exited, been reused or exec'd.
            same_target || memory_bytes=null
        fi
        printf '%s\n' "${'$'}memory_bytes"
    """.trimIndent()

    fun start(version: String, config: LocalRuntimeLaunchConfiguration, port: Int = 4096): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        require(LocalServerChannel.fromVersion(version) == config.channel)
        require(port in 1..65535)
        val auth = buildList {
            if (config.username.isNotBlank()) add("export OPENCODE_SERVER_USERNAME=" + LocalRuntimeCommands.quote(config.username.trim()))
            if (config.password.isNotBlank()) add("export OPENCODE_SERVER_PASSWORD=" + LocalRuntimeCommands.quote(config.password.trim()))
        }.joinToString("\n")
        val proxy = if (config.proxyEnabled && config.proxyUrl.isNotBlank()) {
            listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")
                .joinToString("\n") { "export $it=" + LocalRuntimeCommands.quote(config.proxyUrl.trim()) }
        } else ""
        val guest = """
            set -u
            start_issue() { printf '\nOC_REMOTE_START_ISSUE %s %s %d\n' "${'$'}1" "${'$'}2" "${'$'}3"; exit "${'$'}3"; }
            export HOME=/root
            export PATH="/usr/local/bin:/usr/bin:/bin:/root/.opencode/bin:/root/.local/bin:${'$'}PATH"
            binary=''
            for candidate in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do
                if [[ -x "${'$'}candidate" ]]; then binary="${'$'}candidate"; break; fi
            done
            if [[ -z "${'$'}binary" ]]; then binary=${'$'}(command -v opencode) || start_issue VERSION_PROBE BINARY_MISSING 127; fi
            # Version probing cannot load the user's configuration, projects or authentication.
            version=${'$'}(
                probe=${'$'}(mktemp -d) || exit 1
                trap 'rm -rf -- "${'$'}probe"' EXIT
                export HOME="${'$'}probe" XDG_DATA_HOME="${'$'}probe/data" XDG_CONFIG_HOME="${'$'}probe/config"
                export XDG_STATE_HOME="${'$'}probe/state" XDG_CACHE_HOME="${'$'}probe/cache" TMPDIR="${'$'}probe/tmp"
                mkdir -p "${'$'}TMPDIR" && cd "${'$'}probe" || exit 1
                unset OPENCODE_CONFIG OPENCODE_CONFIG_DIR OPENCODE_CONFIG_CONTENT OPENCODE_BIN_PATH OPENCODE_TEST_HOME
                export OPENCODE_DISABLE_AUTOUPDATE=true
                timeout 20 "${'$'}binary" --version
            )
            probe_exit=${'$'}?
            [[ "${'$'}probe_exit" == 0 ]] || start_issue VERSION_PROBE VERSION_PROBE_FAILED "${'$'}probe_exit"
            version="${'$'}{version//${'$'}'\r'/}"
            [[ "${'$'}version" =~ ^(opencode[[:space:]]+)?v?([12]\.[0-9]+\.[0-9]+([-+][0-9A-Za-z.-]+)?)${'$'} &&
               "${'$'}{BASH_REMATCH[2]}" == ${LocalRuntimeCommands.quote(version)} ]] || start_issue VERSION_PROBE VERSION_CHANGED 1
            unset OPENCODE_PASSWORD OPENCODE_SERVER_USERNAME OPENCODE_SERVER_PASSWORD HTTP_PROXY HTTPS_PROXY ALL_PROXY http_proxy https_proxy all_proxy
            export OPENCODE_DISABLE_AUTOUPDATE=true
            export NO_PROXY=${LocalRuntimeCommands.quote(config.noProxy)} no_proxy=${LocalRuntimeCommands.quote(config.noProxy)}
            $auth
            $proxy
            cd /root || start_issue SERVE PROCESS_EXITED 1
            "${'$'}binary" serve --hostname ${LocalRuntimeCommands.quote(if (config.allowLan) "0.0.0.0" else "127.0.0.1")} --port $port
            start_issue SERVE PROCESS_EXITED "${'$'}?"
        """.trimIndent()
        return """
            # OC_REMOTE_LEGACY_START
            set -u
            start_issue() { printf '\nOC_REMOTE_START_ISSUE %s %s %d\n' "${'$'}1" "${'$'}2" "${'$'}3"; exit "${'$'}3"; }
            [[ ! -e "${'$'}HOME/opencode-local/runtime.sh" && ! -L "${'$'}HOME/opencode-local/runtime.sh" ]] || start_issue PROCESS_CHECK CONTROLLER_CHANGED 1
            ${processFunctions(port)}
            inspect_process
            [[ "${'$'}process_state" == stopped ]] || start_issue PROCESS_CHECK PROCESS_BUSY 1
            if ( : > /dev/tcp/127.0.0.1/$port ) 2>/dev/null; then start_issue PROCESS_CHECK PORT_IN_USE 1; fi
            proot-distro login opencode-debian -- /bin/bash --noprofile --norc -c ${LocalRuntimeCommands.quote(guest)}
            # Guest failures already carry a more precise footer. Do not overwrite it here.
            exit "${'$'}?"
        """.trimIndent()
    }
}

/** The direct proot task stays alive until serve exits; dispatch is never startup success. */
internal suspend fun verifyLegacyRuntimeStart(
    version: String,
    timeoutMs: Long,
    isCurrent: () -> Boolean,
    commandExited: suspend () -> Boolean,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStartOutcome = withTimeoutOrNull(timeoutMs) {
    verifyLegacyRuntimeStart(version, LocalRuntimeStartDeadline(), isCurrent, commandExited, observeHealth)
} ?: LocalStartOutcome.TIMEOUT

internal suspend fun verifyLegacyRuntimeStart(
    version: String,
    deadline: LocalRuntimeStartDeadline,
    isCurrent: () -> Boolean,
    commandExited: suspend () -> Boolean,
    observeHealth: suspend () -> LocalHealthObservation,
): LocalStartOutcome {
    var matching = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartOutcome.STALE
        if (commandExited()) return LocalStartOutcome.UNACKNOWLEDGED
        deadline.awaitingReadiness(version)
        val health = observeHealth()
        deadline.observedHealth(version, health)
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return LocalStartOutcome.STALE
        if (commandExited()) return LocalStartOutcome.UNACKNOWLEDGED
        matching = if (health.healthy && health.version == version) matching + 1 else 0
        if (matching >= 2) return LocalStartOutcome.READY
        delay(500)
    }
}
