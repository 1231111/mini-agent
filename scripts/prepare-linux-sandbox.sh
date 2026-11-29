#!/usr/bin/env bash
# Prepare and verify the host prerequisites for MiniAgent's experimental Linux
# bubblewrap backend. Default mode is check-only; every host mutation is opt-in.
set -Eeuo pipefail

SERVICE_USER="miniagent"
SERVICE_UNIT="mini-agent-app.service"
INSTALL_PACKAGES=0
ENABLE_LINGER=0
CONFIGURE_APP_SERVICE=0

usage() {
  cat <<'EOF'
Usage: prepare-linux-sandbox.sh [options]

Check-only is the default. The script verifies bubblewrap, cgroup v2, the
service user's lingering systemd manager, and a real transient user service
with memory, swap, task, and CPU limits.

Options:
  --service-user USER       Service account (default: miniagent)
  --install-packages        Install bubblewrap/Python/user-bus packages using
                            apt-get or dnf. Requires root and changes the host.
  --enable-linger           Enable and start systemd's lingering user manager.
                            Requires root and changes the host.
  --configure-app-service   Install a systemd drop-in that supplies the user
                            manager bus/runtime paths to the app service.
                            Requires root and changes the host; does not restart it.
  --service-unit NAME       App service unit name (default: mini-agent-app.service)
  --help                    Show this help.

This prepares prerequisites; it does not enable the sandbox in the app and does
not constitute production host or adversarial acceptance.
EOF
}

fail() { echo "ERROR: $*" >&2; exit 1; }
info() { echo "INFO: $*"; }

while (($#)); do
  case "$1" in
    --service-user)
      (($# >= 2)) || fail "--service-user requires a value"
      SERVICE_USER="$2"; shift 2 ;;
    --service-unit)
      (($# >= 2)) || fail "--service-unit requires a value"
      SERVICE_UNIT="$2"; shift 2 ;;
    --install-packages) INSTALL_PACKAGES=1; shift ;;
    --enable-linger) ENABLE_LINGER=1; shift ;;
    --configure-app-service) CONFIGURE_APP_SERVICE=1; shift ;;
    --help|-h) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
done

[[ "$SERVICE_USER" =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || fail "invalid service account name"
[[ "$SERVICE_UNIT" =~ ^[A-Za-z0-9_.@:-]+\.service$ ]] || fail "invalid systemd service unit name"

NEEDS_ROOT=0
((INSTALL_PACKAGES || ENABLE_LINGER || CONFIGURE_APP_SERVICE)) && NEEDS_ROOT=1
if ((NEEDS_ROOT)) && ((EUID != 0)); then
  fail "the selected preparation options require root; run check-only without sudo first"
fi

command -v getent >/dev/null || fail "getent is required to resolve the service account"
getent passwd "$SERVICE_USER" >/dev/null || fail "service account '$SERVICE_USER' does not exist"
SERVICE_UID="$(id -u "$SERVICE_USER")"
[[ "$SERVICE_UID" =~ ^[0-9]+$ ]] || fail "could not resolve a numeric service UID"

if ((CONFIGURE_APP_SERVICE && !ENABLE_LINGER)); then
  command -v loginctl >/dev/null || fail "loginctl is required to verify linger before configuring the app service"
  LINGER_BEFORE="$(loginctl show-user "$SERVICE_USER" -p Linger --value 2>/dev/null || true)"
  [[ "$LINGER_BEFORE" == "yes" ]] || fail "--configure-app-service requires linger; pass --enable-linger as well"
fi

if ((INSTALL_PACKAGES)); then
  [[ -r /etc/os-release ]] || fail "cannot identify Linux distribution from /etc/os-release"
  # shellcheck disable=SC1091
  . /etc/os-release
  DISTRO="${ID:-} ${ID_LIKE:-}"
  case "$DISTRO" in
    *debian*|*ubuntu*)
      command -v apt-get >/dev/null || fail "Debian-family host has no apt-get"
      export DEBIAN_FRONTEND=noninteractive
      apt-get update
      apt-get install -y bubblewrap python3 dbus-user-session
      ;;
    *rhel*|*fedora*|*centos*|*rocky*|*almalinux*)
      command -v dnf >/dev/null || fail "RHEL-family host has no dnf"
      dnf install -y bubblewrap python3 dbus-broker
      ;;
    *) fail "automatic package installation is supported only for Debian/Ubuntu and Fedora/RHEL-family hosts; install bubblewrap, Python 3, and a systemd user bus manually" ;;
  esac
fi

if ((ENABLE_LINGER)); then
  command -v loginctl >/dev/null || fail "loginctl is required to enable linger"
  loginctl enable-linger "$SERVICE_USER"
  systemctl start "user@${SERVICE_UID}.service"
fi

if ((CONFIGURE_APP_SERVICE)); then
  command -v systemctl >/dev/null || fail "systemctl is required to configure the app service"
  systemctl cat "$SERVICE_UNIT" >/dev/null 2>&1 || fail "system service '$SERVICE_UNIT' is not installed"
  DROPIN_DIR="/etc/systemd/system/${SERVICE_UNIT}.d"
  DROPIN_PATH="$DROPIN_DIR/30-miniagent-sandbox-user-manager.conf"
  install -d -m 0755 "$DROPIN_DIR"
  TEMP_DROPIN="$(mktemp "${DROPIN_PATH}.XXXXXX")"
  trap 'rm -f -- "${TEMP_DROPIN:-}"' EXIT
  cat >"$TEMP_DROPIN" <<EOF
[Unit]
Requires=user@${SERVICE_UID}.service
After=user@${SERVICE_UID}.service

[Service]
Environment=XDG_RUNTIME_DIR=/run/user/${SERVICE_UID}
Environment=DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/${SERVICE_UID}/bus
EOF
  chmod 0644 "$TEMP_DROPIN"
  if [[ -f "$DROPIN_PATH" ]]; then
    if cmp -s "$TEMP_DROPIN" "$DROPIN_PATH"; then
      rm -f -- "$TEMP_DROPIN"
    else
      fail "$DROPIN_PATH already exists with different content; inspect it before replacing"
    fi
  else
    mv -f -- "$TEMP_DROPIN" "$DROPIN_PATH"
  fi
  trap - EXIT
  systemctl daemon-reload
  info "installed $DROPIN_PATH; restart $SERVICE_UNIT after checking this host's change window"
fi

# Preparation options can be combined; make sure the service manager is running
# before checking its DBus endpoint. This does not start the application service.
if ((ENABLE_LINGER || CONFIGURE_APP_SERVICE)); then
  systemctl start "user@${SERVICE_UID}.service"
fi

[[ -x /usr/bin/bwrap ]] || fail "bubblewrap is missing at /usr/bin/bwrap"
[[ -x /usr/bin/systemd-run ]] || fail "systemd-run is missing at /usr/bin/systemd-run"
[[ -x /usr/bin/systemctl ]] || fail "systemctl is missing at /usr/bin/systemctl"
[[ -x /usr/bin/python3 ]] || fail "Python 3 is missing at /usr/bin/python3"
[[ -f /etc/ld.so.cache ]] || fail "dynamic linker cache is missing"
[[ -d /etc/alternatives ]] || fail "system alternatives directory is missing"
[[ -r /sys/fs/cgroup/cgroup.controllers ]] || fail "cgroup v2 is not mounted at /sys/fs/cgroup"
[[ "$(stat -fc %T /sys/fs/cgroup)" == "cgroup2fs" ]] || fail "the active cgroup filesystem is not cgroup v2"

command -v loginctl >/dev/null || fail "loginctl is missing"
LINGER="$(loginctl show-user "$SERVICE_USER" -p Linger --value 2>/dev/null || true)"
[[ "$LINGER" == "yes" ]] || fail "linger is not enabled for '$SERVICE_USER'; rerun with --enable-linger"

RUN_DIR="/run/user/${SERVICE_UID}"
[[ -d "$RUN_DIR" ]] || fail "user runtime directory is absent: $RUN_DIR"
[[ "$(stat -c %u "$RUN_DIR")" == "$SERVICE_UID" ]] || fail "user runtime directory is not owned by '$SERVICE_USER'"
[[ -S "$RUN_DIR/bus" ]] || fail "the user systemd bus socket is absent: $RUN_DIR/bus"

run_as_service_user() {
  local -a cmd=(env "XDG_RUNTIME_DIR=$RUN_DIR" "DBUS_SESSION_BUS_ADDRESS=unix:path=$RUN_DIR/bus")
  if ((EUID == SERVICE_UID)); then
    "${cmd[@]}" "$@"
  else
    command -v runuser >/dev/null || fail "runuser is required when checking as root or another account"
    runuser -u "$SERVICE_USER" -- "${cmd[@]}" "$@"
  fi
}

run_as_service_user /usr/bin/systemctl --user show-environment >/dev/null \
  || fail "the service user's systemd manager is not reachable; verify dbus-user-session/dbus-broker and linger"

RUN_ID="$(cat /proc/sys/kernel/random/uuid)"
[[ "$RUN_ID" =~ ^[a-f0-9-]{36}$ ]] || fail "could not create a probe identity"
UNIT="miniagent-sandbox-${RUN_ID}"
PROBE_SCRIPT='cg=$(awk -F: '\''$1 == "0" { print $3 }'\'' /proc/self/cgroup) || exit 121
base=/sys/fs/cgroup$cg
memory=$(cat "$base/memory.max" 2>/dev/null) || exit 122
swap=$(cat "$base/memory.swap.max" 2>/dev/null) || exit 123
pids=$(cat "$base/pids.max" 2>/dev/null) || exit 124
cpu=$(cat "$base/cpu.max" 2>/dev/null) || exit 125
read -r quota period extra <<EOF_CPU
$cpu
EOF_CPU
test -n "$quota" && test -n "$period" && test -z "${extra:-}" \
  && test "$quota" != max && test "$quota" -gt 0 && test "$period" -gt 0 \
  && test "$quota" -le "$period" || exit 126
printf "MINIAGENT_SANDBOX_CGROUP %s %s %s %s\n" "$memory" "$swap" "$pids" "$cpu"
test "$memory" = 134217728 && test "$swap" = 0 && test "$pids" = 16'

set +e
PROBE_OUTPUT="$(run_as_service_user /usr/bin/systemd-run --user --pipe --quiet --wait --collect \
  "--unit=$UNIT" "--description=MiniAgent sandbox preparation $RUN_ID" \
  --property=MemoryAccounting=yes --property=MemoryMax=134217728 \
  --property=MemorySwapMax=0 --property=TasksMax=16 \
  --property=CPUAccounting=yes --property=CPUQuota=100% \
  --property=LimitAS=134217728 \
  --property=LimitNOFILE=256 --property=LimitCORE=0 -- \
  /bin/sh -c "$PROBE_SCRIPT" miniagent-sandbox-preparation 2>&1)"
PROBE_STATUS=$?
set -e
if ((PROBE_STATUS != 0)); then
  run_as_service_user /usr/bin/systemctl --user kill --kill-whom=all --signal=SIGKILL "$UNIT.service" >/dev/null 2>&1 || true
  run_as_service_user /usr/bin/systemctl --user stop "$UNIT.service" >/dev/null 2>&1 || true
  fail "a real transient user service with cgroup limits could not run; no sandbox execution is ready. Probe status=$PROBE_STATUS output=${PROBE_OUTPUT:0:500}"
fi
[[ "$PROBE_OUTPUT" == *"MINIAGENT_SANDBOX_CGROUP 134217728 0 16 "* ]] \
  || fail "the live transient service did not prove the configured cgroup values: ${PROBE_OUTPUT:0:500}"

# Confirm that the transient unit and cgroup have been collected before allowing
# the operator to regard preparation as successful.
for _ in {1..50}; do
  UNIT_LOAD_STATE="$(run_as_service_user /usr/bin/systemctl --user show "$UNIT.service" -p LoadState --value 2>/dev/null || true)"
  if [[ "$UNIT_LOAD_STATE" == "not-found" ]]; then break; fi
  sleep 0.1
done
if [[ "${UNIT_LOAD_STATE:-}" != "not-found" ]]; then
  run_as_service_user /usr/bin/systemctl --user kill --kill-whom=all --signal=SIGKILL "$UNIT.service" >/dev/null 2>&1 || true
  run_as_service_user /usr/bin/systemctl --user stop "$UNIT.service" >/dev/null 2>&1 || true
  fail "preparation transient unit was not collected; inspect systemd user manager"
fi

info "Linux prerequisites are present for '$SERVICE_USER' (uid=$SERVICE_UID), and a real limited user service was created and collected."
info "This is an environment preparation check only; the application still rejects linux-bwrap in production readiness."
