# Linux Bubblewrap Host Preparation

`linux-bwrap` needs more than the Bubblewrap executable: the service account must have a live systemd user manager, a user D-Bus socket, and a delegated cgroup v2 subtree that can enforce the limits used for each task. The preparation script checks those conditions by starting a disposable user service and reading its actual cgroup values.

The script is check-only unless an operator explicitly requests host changes. On a supported Debian/Ubuntu or Fedora/RHEL-family server, the preparation sequence is:

```sh
sudo bash ./scripts/prepare-linux-sandbox.sh \
  --service-user miniagent \
  --install-packages \
  --enable-linger \
  --configure-app-service
```

`--install-packages` uses the configured OS package repositories to install Bubblewrap, Python 3, and the systemd user bus package. `--enable-linger` starts a user manager for the service account without an interactive login. `--configure-app-service` writes a systemd drop-in with that account's runtime and D-Bus socket paths and orders the application after its user manager. It reloads systemd but does not restart the app. Review the resulting drop-in and restart the application through the site's normal change process.

To check a previously prepared host without changing it:

```sh
bash ./scripts/prepare-linux-sandbox.sh --service-user miniagent
```

The check verifies the user bus and launches a short transient service with bounded memory, swap, task, CPU, address-space, and file-descriptor limits. It reads `memory.max`, `memory.swap.max`, `pids.max`, and `cpu.max` from the service's real cgroup and confirms systemd collected the transient unit afterward. A failed check exits nonzero and must keep sandbox execution disabled.

This script prepares prerequisites; it does not turn on `linux-bwrap`, relax the production readiness gate, or replace live acceptance on each supported production distribution and kernel. It does not establish resistance to kernel escapes, JVM crashes, malicious filesystem races, or systemd failure. The production validator continues to reject `linux-bwrap` until those separate acceptance gates pass.
