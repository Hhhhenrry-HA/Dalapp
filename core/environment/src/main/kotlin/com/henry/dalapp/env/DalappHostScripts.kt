package com.henry.dalapp.env

// Management scripts are fixed application code. Only a validated staging path, digest and
// transaction ID are interpolated, as shell-quoted literals. RPC data never enters a script.
internal object DalappHostScripts {
    private fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
    private fun script(body: String) = "/bin/sh -c " + quote(body.trimIndent().replace('§', '$'))

    private val paths = """
        set -eu
        umask 077
        PATH=/usr/bin:/bin
        export PATH
        unset JAVA_HOME JAVA_OPTS DALAPP_SERVER_OPTS
        root="§HOME/.local/share/dalapp-server"
        units="§HOME/.config/systemd/user"
        unit="§units/dalapp-server.service"
        current="§root/current"
        data="§root/data"
        name=dalapp-server.service
        owner=dalapp-managed-install-v1
        managed_root() {
            [ -d "§root" ] && [ ! -L "§root" ] && [ -f "§root/owner" ] &&
                [ ! -L "§root/owner" ] && [ "§(cat "§root/owner")" = "§owner" ]
        }
        managed_unit() {
            [ -f "§unit" ] && [ ! -L "§unit" ] &&
                [ "§(head -n 1 "§unit")" = "# §owner" ]
        }
        exists() { [ -e "§1" ] || [ -L "§1" ]; }
        supported_data() {
            [ ! -L "§data" ] || return 1
            # A previous successful activation was confirmed by a running daemon, never an empty tree.
            if managed_unit && ! exists "§data/server.sqlite"; then return 1; fi
            if ! exists "§data"; then return 0; fi
            [ -d "§data" ] && ! exists "§data/config.json" || return 1
            if exists "§data/server.lock"; then
                [ -f "§data/server.lock" ] && [ ! -L "§data/server.lock" ] && [ ! -s "§data/server.lock" ] || return 1
            fi
            if exists "§data/server.sqlite"; then
                [ -f "§data/server.sqlite" ] && [ ! -L "§data/server.sqlite" ] && [ -s "§data/server.sqlite" ] || return 1
                if exists "§data/api.sock"; then
                    [ -S "§data/api.sock" ] && [ ! -L "§data/api.sock" ] || return 1
                fi
                for suffix in -wal -shm -journal; do
                    sidecar="§data/server.sqlite§suffix"
                    if exists "§sidecar"; then [ -f "§sidecar" ] && [ ! -L "§sidecar" ] || return 1; fi
                done
            else
                # The daemon creates its lock before the database and binds its socket only afterwards.
                unexpected=§(find "§data" -mindepth 1 -maxdepth 1 ! -name server.lock -print -quit) || return 1
                [ -z "§unexpected" ]
            fi
        }
        user_bus() {
            XDG_RUNTIME_DIR="/run/user/§(id -u)"
            DBUS_SESSION_BUS_ADDRESS="unix:path=§XDG_RUNTIME_DIR/bus"
            export XDG_RUNTIME_DIR DBUS_SESSION_BUS_ADDRESS
        }
        service_conflict() {
            fragment=§(systemctl --user show --property=FragmentPath --value "§name" 2>/dev/null || true)
            dropins=§(systemctl --user show --property=DropInPaths --value "§name" 2>/dev/null || true)
            [ -n "§dropins" ] || { [ -n "§fragment" ] && [ "§fragment" != "§unit" ]; }
        }
        lock_host() {
            lock="§HOME/.dalapp-server-lock-v1"
            if ! exists "§lock"; then (set -C; : > "§lock") 2>/dev/null || true; fi
            [ -f "§lock" ] && [ ! -L "§lock" ] && [ -O "§lock" ] || exit 70
            exec 9<"§lock"
            flock "§1" -w 10 9 || exit 71
        }
    """.trimIndent()

    val inspect: String = script(paths + "\n" + """
        os=§(uname -s)
        arch=§(uname -m)
        java=§(java -version 2>&1 | sed -n '1s/.*version "\([0-9][0-9]*\).*/\1/p')
        user_bus
        systemd=0; linger=0; installed=0; running=0; tools=1; conflict=0
        if systemctl --user show-environment >/dev/null 2>&1; then systemd=1; fi
        if [ "§(loginctl show-user "§(id -u)" -p Linger --value 2>/dev/null)" = yes ]; then linger=1; fi
        for tool in unzip sha256sum find flock mktemp systemctl loginctl; do
            command -v "§tool" >/dev/null 2>&1 || tools=0
        done
        if exists "§root" && ! managed_root; then conflict=1; fi
        if exists "§unit" && ! managed_unit; then conflict=1; fi
        if [ "§systemd" = 1 ] && service_conflict; then conflict=1; fi
        pending=0; unsupported_data=0
        if managed_root; then
            supported_data || unsupported_data=1
            if exists "§root/pending" || exists "§root/committed"; then pending=1; fi
            if [ -L "§current" ] || [ -L "§data" ] || { [ "§pending" = 0 ] && exists "§root/previous"; }; then conflict=1; fi
            if [ -x "§current/bin/dalapp-server" ] && managed_unit; then installed=1
            elif [ "§pending" = 0 ] && { exists "§current" || managed_unit; }; then conflict=1; fi
        elif managed_unit; then conflict=1
        fi
        if [ "§installed" = 1 ] && systemctl --user is-active --quiet "§name"; then running=1; fi
        bytes=§(df -Pk "§HOME" | awk 'NR == 2 && §4 ~ /^[0-9]+§/ { printf "%.0f", §4 * 1024 }')
        printf 'os=%s\narch=%s\njava=%s\nsystemd=%s\nlinger=%s\ninstalled=%s\nrunning=%s\nbytes=%s\ntools=%s\nconflict=%s\npending=%s\nunsupported_data=%s\n' \
            "§os" "§arch" "§java" "§systemd" "§linger" "§installed" "§running" "§bytes" "§tools" "§conflict" "§pending" "§unsupported_data"
    """.trimIndent())

    val stage: String = script("""
        set -eu
        umask 077
        mktemp -d "§HOME/.dalapp-stage.XXXXXXXXXX"
    """)

    fun cleanup(stage: String): String {
        require(isDalappStage(stage))
        return script(paths + "\nlock_host -x\nrm -rf -- ${quote(stage)}")
    }

    private val rollback = """
        rollback() {
            if [ "§mode" = upgrade ]; then
                if [ -d "§root/previous" ]; then
                    systemctl --user stop "§name" || return 1
                    rm -rf -- "§current" && mv -- "§root/previous" "§current" || return 1
                fi
                systemctl --user start "§name" || return 1
            else
                if managed_unit; then
                    systemctl --user disable --now "§name" || return 1
                    rm -- "§unit" || return 1
                    systemctl --user daemon-reload || return 1
                elif exists "§unit"; then
                    return 1
                fi
                rm -rf -- "§current" || return 1
            fi
            rm -- "§root/pending"
        }
    """.trimIndent()

    fun activate(stage: String, sha256: String, token: String, upgrading: Boolean): String {
        require(isDalappStage(stage))
        require(sha256.matches(Regex("[a-f0-9]{64}")))
        require(UUID_PATTERN.matches(token))
        val mode = if (upgrading) "upgrade" else "install"
        return script(paths + "\n" + rollback + "\n" + """
            mode=$mode
            stage=${quote(stage)}
            user_bus
            lock_host -x
            service_conflict && exit 72
            [ -d "§stage" ] && [ ! -L "§stage" ] && [ -O "§stage" ] || exit 72
            actual=§(sha256sum < "§stage/release.zip")
            [ "§{actual%% *}" = ${quote(sha256)} ] || exit 73
            mkdir "§stage/unpacked"
            unzip -q "§stage/release.zip" -d "§stage/unpacked"
            release="§stage/unpacked/dalapp-server"
            [ -z "§(find "§stage/unpacked" ! -type f ! -type d -print -quit)" ] || exit 73
            [ -f "§release/bin/dalapp-server" ] || exit 73
            for relay in dalapp-rpc-amd64 dalapp-rpc-arm64; do
                [ -f "§release/libexec/§relay" ] || exit 73
                chmod 700 "§release/libexec/§relay"
            done
            chmod 700 "§release/bin/dalapp-server"
            if ! exists "§root"; then
                [ "§mode" = install ] && ! exists "§unit" || exit 72
                mkdir -p "§HOME/.local/share"
                mkdir "§root"
                printf '%s\n' "§owner" > "§root/owner"
            fi
            managed_root && ! exists "§root/pending" && ! exists "§root/committed" && ! exists "§root/previous" &&
                [ ! -L "§data" ] && [ ! -L "§current" ] || exit 72
            if [ "§mode" = upgrade ]; then
                managed_unit && [ -x "§current/bin/dalapp-server" ] || exit 72
            else
                ! exists "§unit" && ! exists "§current" || exit 72
            fi
            # Do not stop or replace a working service if the retained data belongs to another format.
            supported_data || exit 72
            mkdir -p "§units" "§data"
            printf '%s %s\n' ${quote(token)} "§mode" > "§root/pending"
            on_exit() {
                result=§?
                trap - EXIT HUP INT TERM
                if [ "§result" -ne 0 ]; then rollback || exit 75; fi
                exit "§result"
            }
            trap on_exit EXIT
            trap 'exit 74' HUP INT TERM
            if [ "§mode" = upgrade ]; then
                systemctl --user stop "§name"
                mv -- "§current" "§root/previous"
            fi
            mv -- "§release" "§current"
            if [ "§mode" = install ]; then
                (set -C; cat > "§unit") <<'DALAPP_UNIT'
            # dalapp-managed-install-v1
            [Unit]
            Description=Dalapp Server
            [Service]
            Type=simple
            UMask=0077
            WorkingDirectory=%h/.local/share/dalapp-server/data
            Environment="DALAPP_SERVER_DATA=%h/.local/share/dalapp-server/data"
            Environment=PATH=/usr/bin:/bin
            ExecStart="%h/.local/share/dalapp-server/current/bin/dalapp-server" serve
            Restart=on-failure
            [Install]
            WantedBy=default.target
            DALAPP_UNIT
                systemctl --user daemon-reload
                systemctl --user enable "§name"
            fi
            systemctl --user start "§name"
            systemctl --user is-active --quiet "§name"
        """.trimIndent())
    }

    private val getPending = """
        managed_root && [ -f "§root/pending" ] && [ ! -L "§root/pending" ] || exit 72
        read -r token mode < "§root/pending"
        case "§mode" in install|upgrade) ;; *) exit 72 ;; esac
    """.trimIndent()

    fun finish(expected: String, commit: Boolean): String {
        require(UUID_PATTERN.matches(expected))
        val action = if (commit) """
            managed_unit && supported_data && systemctl --user is-active --quiet "§name" || exit 75
            mv -- "§root/pending" "§root/committed" || exit 75
            rm -rf -- "§root/previous" && rm -- "§root/committed" || exit 75
        """.trimIndent() else "rollback || exit 75"
        return script(paths + "\n" + rollback + "\nuser_bus\nlock_host -x\n" + getPending +
            "\n[ \"§token\" = ${quote(expected)} ] || exit 72\n" + action)
    }

    val recover: String = script(paths + "\n" + rollback + "\nuser_bus\nlock_host -x\n" + """
        managed_root && [ ! -L "§current" ] && [ ! -L "§root/previous" ] || exit 72
        service_conflict && exit 72
        if exists "§root/committed"; then
            ! exists "§root/pending" && [ -f "§root/committed" ] && [ ! -L "§root/committed" ] &&
                managed_unit && [ -x "§current/bin/dalapp-server" ] || exit 72
            rm -rf -- "§root/previous" && rm -- "§root/committed" || exit 75
            exit 0
        fi
        if ! exists "§root/pending" && ! exists "§root/previous"; then exit 0; fi
    """.trimIndent() + "\n" + getPending + "\nrollback || exit 75")

    private fun executeRpc(discoverLegacy: Boolean): String {
        // Discovery only: older releases have no native helper. Never forward user data to them.
        val discovery = if (!discoverLegacy) "" else """
            if ! exists "§current/libexec"; then
                cd -- "§data"
                printf '%s\n' '{"action":"ping"}' | "§current/bin/dalapp-server" rpc
                exit
            fi
        """.trimIndent()
        return """
            [ -d "§data" ] && [ ! -L "§data" ] && [ ! -L "§current" ] && [ -x "§current/bin/dalapp-server" ] || exit 72
            $discovery
            [ -d "§current/libexec" ] && [ ! -L "§current/libexec" ] || exit 72
            case "§(uname -m)" in
                x86_64) relay="§current/libexec/dalapp-rpc-amd64" ;;
                aarch64|arm64) relay="§current/libexec/dalapp-rpc-arm64" ;;
                *) exit 72 ;;
            esac
            [ -f "§relay" ] && [ ! -L "§relay" ] && [ -x "§relay" ] || exit 72
            exec "§relay" "§data/api.sock" ${DalappRpcLimits.MAX_REQUEST_BYTES} ${DalappRpcLimits.MAX_REPLY_BYTES}
        """.trimIndent()
    }

    val rpc: String = script(paths + "\nlock_host -s\nmanaged_root && managed_unit && ! exists \"§root/pending\" && ! exists \"§root/committed\" || exit 72\n" + executeRpc(discoverLegacy = true))

    fun pendingRpc(expected: String): String {
        require(UUID_PATTERN.matches(expected))
        return script(paths + "\nlock_host -s\n" + getPending +
            "\n[ \"§token\" = ${quote(expected)} ] || exit 72\n" + executeRpc(discoverLegacy = false))
    }

    val uninstall: String = script(paths + "\n" + """
        user_bus
        lock_host -x
        if ! exists "§root" && ! exists "§unit"; then exit 0; fi
        managed_root && ! exists "§root/pending" && ! exists "§root/committed" && ! exists "§root/previous" || exit 72
        service_conflict && exit 72
        if ! exists "§unit" && ! exists "§current"; then exit 0; fi
        managed_unit && [ ! -L "§current" ] || exit 72
        systemctl --user disable --now "§name"
        rm -rf -- "§current"
        rm -- "§unit"
        systemctl --user daemon-reload
    """.trimIndent())

    /**
     * One line per relayed device in the login's ordinary authorized_keys, found by its marker.
     * The key may only listen on its own VPS loopback port: no shell, PTY, agent or outbound forward.
     */
    fun authorizeRelay(serverId: String, publicKey: String, listenPort: Int): String {
        require(UUID_PATTERN.matches(serverId) && ClientLoginKey.validPublicKey(publicKey) && listenPort in RelayRoute.RELAY_PORTS)
        val line = "restrict,port-forwarding,permitlisten=\"127.0.0.1:$listenPort\",permitopen=\"127.0.0.1:1\"," +
            "command=\"/bin/false\" ssh-ed25519 $publicKey dalapp-relay-$serverId"
        return script(relayKeys(serverId) + "\nprintf '%s\\n' ${quote(line)} >> \"§tmp\"\nfinish_keys")
    }

    fun revokeRelay(serverId: String): String {
        require(UUID_PATTERN.matches(serverId))
        return script(relayKeys(serverId) + "\nfinish_keys")
    }

    private fun relayKeys(serverId: String) = """
        umask 077
        dir="§HOME/.ssh"
        file="§dir/authorized_keys"
        [ ! -L "§dir" ] && [ ! -L "§file" ] || exit 72
        mkdir -p "§dir" && chmod 700 "§dir" || exit 72
        [ -e "§file" ] || : > "§file" || exit 72
        [ -f "§file" ] || exit 72
        tmp="§file.dalapp.§§"
        grep -v ' dalapp-relay-$serverId§' "§file" > "§tmp"
        [ §? -le 1 ] || { rm -f -- "§tmp"; exit 72; }
        finish_keys() { chmod 600 "§tmp" && mv -f -- "§tmp" "§file" || { rm -f -- "§tmp"; exit 72; }; }
    """.trimIndent()

    private val UUID_PATTERN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
}
