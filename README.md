# qits-system-runner-daemon

The **qits target runner**: a container you start on any Linux machine with docker so that machine
becomes an **execution target** of qits-system — a host with typed slots that runs the **leases**
qits-system allocates it: coding workspaces (qits-workspaces) and project front desks
(qits-projects), release steps and image builds (qits-release), one lease per run. It registers once, holds one outbound
connection to qits-system's own host, `system.qits.<domain>`, and keeps every lease it is told
about converged as a plain `docker run` container on this machine, under its slot type's fixed
policy.

qits-system keeps the leases — which lease, on which target, with which spec. The runner only
starts, recreates, stops and removes the lease containers it is told to, and reports what it has.

    ./mvnw verify                                                          # the JVM suite
    docker build -t qits-system-runner:dev -f docker/Dockerfile .          # the image (see docker/Dockerfile)

## Identity

Every name the runner uses is derived from these roots (`SystemRunnerProtocol`, built into
`SystemRunnerIdentity`; the toolkit's `KnownRunnerNamespaces.SYSTEM` holds the first four):

| | |
|---|---|
| kind | `targets` |
| environment prefix | `QITS_SYSTEM_RUNNER_` |
| label root | `qits.system.runner` |
| name prefix | `qits-system-runner` |
| image | `qits/qits-system-runner` |
| state directory | `/var/lib/qits-system-runner` |
| register door | `/system/api/targets/{id}/register` |
| control socket | `/system/targets/socket` |
| log source | `qits-system-runner` |
| work label suffix | `lease` (`qits.system.runner.lease=<leaseId>`) |
| held / adopted lists | `heldLeases` / `adoptedLeases` |
| capability version | `1` |

## What the runner does with a lease

The server's `estate` is the whole desired state of this target, and the runner converges every
lease in it (`SystemRunnerDomain`, `LeaseLauncher`):

- **RUNNING, no container, its image not here** — reported `STARTING` while the image (and, for an
  IMAGE_BUILD lease, the builder's image) is pulled in the background (`ImagePulls`: at most two pulls at
  once, one per image), under the runner's own registry login, never your docker config. The pull
  never holds the convergence: ends, other leases and the inventory go on at once, and the pull's
  end converges the estate again. A failed pull is `FAILED` with docker's words.
- **RUNNING, no container, its image here** — the work volume and the node's credential and cache
  volumes are created labelled, and the lease is `docker run` under its `SlotPolicy`.
- **RUNNING, same spec hash** — left alone; reported `RUNNING`, or `EXITED` with its exit code. An
  exited lease is **never restarted** by the runner: its owner ends it.
- **RUNNING, another spec hash** — stopped, the container removed (never its work volume), run
  again with the new spec.
  The **release preparer** is replaced later: its old container runs on, and takes commands and
  memory changes, until the new image is on the node and no command runs in it (qits-4734). A
  failed pull leaves it running.
- **ENDED** — stopped and removed; the work volume stays.
- A lease container the estate no longer lists is stopped and removed — and nothing at all is
  removed before an estate has arrived on the current connection.
- Every **`estate.workVolumes`** work key whose volume is not on the node is made, labelled as a
  lease's work volume, before the leases are converged (qits-3372): a release request holds its
  volume before its first step. One the same estate purges is never made, and a key that cannot be
  part of a name is skipped with one WARN. A volume the list no longer names stays.
- A **work volume is removed only on an `estate.purges` entry** naming it (one of this runner's
  own, or a retired runner's adopted volume), and never while a RUNNING lease of the estate mounts
  it.
- Every **`estate.warmImages`** reference not on the node is pulled in the background, so the
  first lease of a newly released slot image does not wait for a cold pull (qits-1692) — on a
  pool of its own, one at a time, so a lease's pull never waits behind one. A lease needing an
  image being warmed shares that pull; one whose warm pull is still queued pulls it at once. A
  warm pull never holds the convergence and never fails a lease; one that fails is logged once and
  tried again when a later estate (or a reconnect's `Ack`, from the kept estate) names the image.
  The housekeeping that removes old lease images keeps every warm image of the latest estate.
- **A speculative pull keeps the disk's reserve** (qits-4266, `PullRoom`): a warm pull and the
  pre-pull at the `Ack` are not started when the free disk under the state directory (docker's
  data root, the figure the `usage` frame reports) less the image's estimated size would fall
  below the reserve — the larger of `20GiB` and `15%` of the disk unless
  `QITS_SYSTEM_RUNNER_PULL_RESERVE` says otherwise. The size is the largest image of the same
  repository already on the node (`docker image inspect --format {{.Size}}`), else 5 GiB. A
  refused image is logged once, WARN, with the figures (`system-runner does not pull <image> ahead
  of need: 25.0 GiB free of 150.0 GiB, less about 4.1 GiB for the image, leaves 20.9 GiB, below the
  pull reserve of 22.5 GiB (20.0 GiB or 15%)`), and once, INFO, when it fits again; each estate
  asks again. A disk that cannot be read refuses nothing. A lease's own pull is never refused: the
  lease needs it. On 2026-12-20 the platform host's image store took its last free gigabytes and
  every Postgres there refused writes.
- **Old platform images are removed** by a housekeeping pass (`LeaseImagesPass`), once an estate
  has been taken. It looks at the repositories of the current images, at every repository under the
  `Ack`'s slot image prefixes — also for slot types this node runs no lease of, so a node whose
  desk slots went to 0 does not keep its last project-agent image — and at the node mirror's and
  the runner's own repository inside the platform registry (`<host>/<namespace>/` of a slot
  prefix). It removes each image there that is not current, not the mirror's or the runner's
  running image, and that no container, running or stopped, was created from; `<none>` rows (an
  image only its digest names, which `docker image prune` leaves on the containerd store) by their
  id. `docker image rm` without `-f`, never a prune. Images outside the platform registry are
  never looked at (qits-3545). It runs at every housekeeping (6 h) and, on a `NODE` target (the
  platform host), **right after every pull that succeeded** — a lease's, a warm one, the pre-pull
  or the login probe's (qits-4266): a slot image's new version is gigabytes, and the one it
  superseded goes as soon as no container uses it, not hours later. Pulls that settle together
  share one pass, on a thread of its own. A person's own machine (`OWN`) keeps the 6-hour rhythm.
- **Host cleanup** (qits-4261) — see "Host cleanup: the only node-wide removals" below.

### Host cleanup: the only node-wide removals

Everything above selects by the runner's own label or a name it derived. Exactly four things the
runner does decide over the whole node, and nothing else does:

| What | When | May remove | Never removes |
|---|---|---|---|
| the toolkit's `DanglingImagesPass` (`docker image prune -f`) | every housekeeping (6 h) | dangling images | anything tagged; never `-a` |
| `GC_IMAGES` | on demand only (`docker` frame) | on **NODE**: every image no container (running or stopped) names or runs on, not `PROTECTED`, not pinned, older than `minAge` — dangling by id, tagged by every tag; on **OWN**: dangling ones only. One at a time, paced (qits-4367) | an image in use (by reference or by id), one the runner uses itself (its estate's images and warm images, the probe, mirror, builder and its own image), a pinned one, a young one, a large one while an image build runs (`BUSY`); never forced, so docker's own in-use refusal still stands |
| `GC_VOLUMES` | on demand; and in housekeeping on **NODE** (`minAge` PT1H) | on **NODE** only: anonymous volumes (64-hex name or docker's `com.docker.volume.anonymous` label) no container mounts (`dangling=true`), older than `minAge` | any named volume; anything on **OWN** |
| `GC_BUILD_CACHE` | on demand; and in every housekeeping | docker's builder cache down to `keepStorageBytes` (`docker builder prune --all --force --keep-storage`), the runner's own buildkitd's down to the same (`buildctl prune --keep-storage` inside it); on **NODE** also each `buildx_buildkit_*` builder's down to `builderKeepStorageBytes` | the cache below the keep-storage: no prune ever empties a cache |

**The scope is per target and a safety rule.** `estate.hostCleanup` is `OWN` (the default: null,
absent or any unknown value) or `NODE`; the runner applies the latest estate's to the on-demand ops
and to housekeeping. A person's own machine (a laptop, a workstation) stays `OWN`: a node-wide prune
there would delete their images and volumes. The platform host (`localhost`) is `NODE`.

**Housekeeping never removes unpinned tagged images**: it has no pins. That is `GC_IMAGES`, on
demand, with the caller's `keep` and `keepPrefixes`. The scheduled subset is `HostCleanupPass`, a
domain pass after `LeaseImagesPass`: the build-cache prune with the default keep-storage (10 GiB)
and, on `NODE`, the anonymous-volume prune. Its report is logged as one line of counts (the whole
report at DEBUG).

**Missing is never destructive.** A missing `gc` body or `dryRun` is a dry run; a missing `minAge`
is PT6H for images and PT1H for volumes (`PT0S` protects nothing by age); a missing
`keepStorageBytes` is 10 GiB and a missing `builderKeepStorageBytes` is the `keepStorageBytes`. A
dry run decides and reports what a real run would remove and removes nothing. Each answer is
the report shape the retired qits-containers-service used (`ImageGcResponse`, `VolumeGcResponse`,
`BuildCacheGcResponse`) plus `scope` and `targetId`; reasons are `IN_USE`, `PROTECTED`, `PINNED`,
`TOO_YOUNG`, `OUT_OF_SCOPE`, `BUSY`, `NOT_ATTEMPTED` kept and `DANGLING`, `UNPINNED` removed for
images (the image report also carries `stopped`, below), and `IN_USE`,
`NAMED`, `TOO_YOUNG`, `OUT_OF_SCOPE` kept and `ANONYMOUS_UNUSED` removed for volumes. Every
listing and prune runs under 600 s; a listing docker did not answer whole is `FAILED` before
anything is removed, a single refused removal is that item's `failed` row. qits-system records each
on-demand run in the target's docker audit trail like the other `docker` ops.

**The image removals are paced** (qits-4367). On 2026-12-22 a 13.4 GB removal on ws-proof held
docker's image store for four minutes under a large image build on the same disk, and docker
answered nothing meanwhile. So `GC_IMAGES`:

- keeps an image larger than `QITS_SYSTEM_RUNNER_GC_BUSY_IMAGE_SIZE` (1 GB) `BUSY` while an image
  build lease runs on the node — an `IMAGE_BUILD` entry of the latest estate wanted running that the
  last inventory did not report ended, the leases that build on the runner's buildkitd. Asked in
  process, per image; the next pass takes it. A dry run decides it the same way;
- removes one image at a time, `QITS_SYSTEM_RUNNER_GC_REMOVAL_PAUSE` (10 s) apart;
- asks `docker version` (10 s) before each removal. When docker does not answer, the pass stops:
  every candidate it did not reach is kept `NOT_ATTEMPTED` (never `failed`), and the report's
  `stopped` says why; it is null when the pass ran through;
- reads "in use" by image **id** as well as by reference: `docker ps -a -q --no-trunc`, then
  `docker inspect --type container --format {{.Image}}` of 100 ids at a time. `docker ps
  --format {{.Image}}` prints the reference a container was created from, so once its tag had moved
  the old image looked unused and only docker's refusal kept it. A container gone between the two
  reads protects nothing; any other failure of either read fails the run, as the reference listing
  does.

`DISK_USAGE` backs off after a timeout (qits-4367): the 120 s deadline kills the CLI, never dockerd's
walk of every volume, so for `QITS_SYSTEM_RUNNER_DISK_USAGE_BACKOFF` (1 h) after a `docker system df`
that timed out the op answers `FAILED` at once — "backing off since <time>" — without asking docker.

It reports an `inventory` at the greeting, around every convergence and whenever the periodic look
sees a change; probes the agent logins on the credential volume (`loginState`) after every
connection, on request, then every 5 minutes while either is not PRESENT and hourly otherwise; and
answers a `healthCheck` with the toolkit's `docker`, `nodeInventory` and `session` checks plus
`login` (reports only — the server decides), `buildkit`, `network` and `resolvers` (see "The build
plane") and `nodeMirror` (reports only, see "The node mirror"). It never asks for work: there is no
`reserve`, the server allocates.

A container docker does not answer an inspect of within 10 s holds no report up (qits-4383): it is
reported as last known, without its memory limit, and never left out, since qits-system takes an
ending lease that is missing from a report as ended. A container the estate does not list is not
removed before docker answers for it.

**A docker that does not answer fails no lease** (`LeaseLauncher`, `DockerSilence`), since
qits-system ends a `FAILED` lease and its container is then removed. `FAILED` means that docker
answered that the lease cannot run, or that the runner refuses it. Where a call timed out, docker
could not be reached, is overloaded or still busy with the same container, the lease is
`RUNNING` as last seen, else `STARTING` with `waits for docker: <why>`, and the next estate tries
again. A container that docker made after the deadline is joined to its networks and started, not
made twice; `EXITED` is only a container docker calls `exited` and that is not being replaced. A
finished build of a pushed image is reported `EXITED` 0 only with the digest from its log, and
`FAILED` when there is none for 30 minutes. Two limits keep a lease from waiting for ever: a pull
fails it at its own deadline (30 min), and so do 30 minutes in which docker answers that the lease
has no container, or one that does not run and is to be started or replaced, but does not do it. A
lease whose container runs, or may run, has no limit, and is not failed because docker did not
remove it. An ended lease's container is stopped and removed even when docker does not answer an
inspect of it.

### Memory and OOM kills

Every `inventory` carries what the node's cgroup v2 tree says about memory (qits-1818), so an OOM
kill is visible without host access (`CgroupMemory`, `MemorySampler`). The tree is read where
`QITS_SYSTEM_RUNNER_HOST_CGROUP` points (the install line binds the node's at `/qits/host-cgroup`
read-only); without it every cgroup-derived fact is null, never an error.

- **Per lease**: `oomKills` (its cgroup's `memory.events` `oom_kill`), `oomEvents` (`oom`: its own
  limit was hit) and `memoryPeakBytes` (`memory.peak`, kernel 5.19+), read from
  `system.slice/docker-<id>.scope` (systemd cgroup driver, from `docker info`) or `docker/<id>`
  (cgroupfs), else from a directory naming the container id at most three levels down. An `EXITED`
  lease keeps the last values read while it ran — its cgroup is gone — plus docker's `OOMKilled`
  as `oomKilled`.
- **A kill inside a lease's image build** (qits-3739): an IMAGE_BUILD lease's `RUN` steps run
  in the target's builder, not its container — buildkitd's runc worker puts each in
  `/buildkit/<exec id>` of its own cgroup namespace, so on the host
  `system.slice/docker-<builder>.scope/buildkit/<exec id>` (cgroupfs:
  `docker/<builder>/buildkit/<exec id>`). The builder's `memory.events` `oom_kill` is read while
  such a lease runs (or ran at the previous look — the build the kill failed has usually exited by
  the next one), and each rise is added to the `oomKills` of every such lease: the step's id does
  not say whose build it is, and a per-build `cgroup-parent` would be in every `RUN`'s cache key,
  so concurrent builds each get the kill they shared the builder's cap for. A rise while no such
  lease runs is nobody's; a replaced builder counts from zero.
- **For the node**: `node.nodeOomKills` (the root's `memory.events` `oom_kill` — the LXC's own
  counter; null on a bare host, whose root has no `memory.events`), `node.kernelOomKills`
  (`/proc/vmstat`: every OOM kill on the physical host), `node.memoryMaxBytes` (the root's
  `memory.max`, null when `max`), and `node.memoryTotalBytes` (`/proc/meminfo`'s `MemTotal`,
  qits-2362: the figure left to size a bare host by — localhost, a workstation — whose root
  cgroup is always `max`), and `node.builderMemoryBytes` (qits-2503: the shared builder's
  `--memory` cap — the node's release memory the `Ack` names, else `_BUILDER_CONCURRENT_BUILDS` × 8
  GiB, qits-3957 — configuration, reported whether or not the builder exists, because its builds
  run outside every lease's cap), and `node.builderConcurrentBuilds` (qits-2568: how many 8 GiB
  builds that cap holds, qits-3957 — placement lets at most that many plus one image-building leases onto the target). Last,
  `node.memoryAvailableBytes` (qits-2844: `/proc/meminfo`'s `MemAvailable`), `node.swapTotalBytes`
  and `node.swapFreeBytes` (`/proc/meminfo`'s `SwapTotal` and `SwapFree`), and
  `node.memoryPressureFullAvg300` (`/proc/pressure/memory`'s `full` line's `avg300=`) — so the
  platform sees host memory pressure, not only an OOM kill after the fact. Read from `meminfo` and
  `pressure/memory` beside `vmstat` (`CgroupSettings`); inside the runner's own container both
  report the HOST's figures, since neither file is namespaced by the kernel, which is exactly what
  this is for. Then `node.cpuCount` (qits-3958: the CPUs in `/sys/devices/system/cpu/online`, else
  the JVM's count) and `node.cpuLoad1` (`/proc/loadavg`'s first field, the host's), which release
  admission counts CPU by. Last `node.cpuPressureSomeAvg10` and `node.ioPressureFullAvg60` (qits-4386:
  percent of the time in which some process waited for a CPU, and in which all of them waited for a
  disk): the node's own cgroup's `cpu.pressure` and `io.pressure`, else `/proc/pressure`, which in an
  LXC also counts disks the node does not use. The load counts both kinds of waiting. Left out where
  the kernel has no PSI.

A change in any OOM counter sends an `inventory`; the peak does not, until it grew by 64 MiB from
the value last reported — so a growing lease costs one frame per 64 MiB, not one per look. The load
is rounded to one decimal and moves only by 0.5 or more, for the same reason, and the CPU and disk
pressures by 5 points or more.

Every docker call of the runner that took over 5 s is logged once, when it is over: `docker run took
47 s`, with its verb and no argument (`SlowDockerCalls`). Event streams, sign-ins and the watchers of
running commands are not.

### Docker events and kernel lines

The runner ships two kinds of record about its node to qits-observability (qits-3206,
`ContainerEvents`, `KernelLog`), into a bucket of the target's own that holds nothing else:
`_service/qits-target-<target id>`, resource `qits.target.id=<target id>`, never the runner's own
log. `qits targets list -o json` maps a target's name to its id. Every record carries
`qits.node.record`: `docker-event` or `kernel`.

- **`docker-event`**: `start`, `die`, `oom`, `kill` and `restart` of every container on the node,
  leases or not. Time is the event's own. The body is one line — `die <name> exit 137`, `kill
  <name> signal 15`, `start <name>`, `oom <name>` — and the attributes are `docker.event`,
  `container.id` (full), `container.name`, `container.image`, `exit.code` (die only), `signal`
  (kill only) and `qits.lease.id` when the name is one of this runner's lease containers; no other
  attribute or label of the container's. WARN for `oom` and a `die` with a non-zero exit code, INFO
  otherwise. One `docker events` stream is held for an hour at a time and started again with
  `--since` the last event seen; an event at or before it is skipped, so nothing is shipped twice.
  The last event's time is kept in `<stateDir>/docker-events.cursor`, so a restarted runner (every
  self-update is one) ships what happened while it was down; a time older than an hour is ignored
  and the runner starts from now. A failing stream is one WARN with docker's reason, one INFO when
  it is back, and a retry backing off from 1 s to 30 s.
- **`kernel`**: the kernel log's OOM kills and fatal faults — lines containing `Out of memory`,
  `oom-kill:`, `Killed process`, `invoked oom-killer`, `segfault at` or `general protection fault`,
  nothing else. Always WARN. The body is the kernel's text; the attributes are `kernel.seq`,
  `kernel.priority` (the syslog priority as the kernel wrote it, facility bits included: `3` is
  `kern.err`, `6` `kern.info`) and `container.id` when the line names a docker cgroup
  (`docker-<id>.scope` or `/docker/<id>`), plus `qits.lease.id` when that container is one of this
  runner's leases as the last look listed it (qits-3739). A line in the builder's cgroup carries
  `buildkit.exec.id` (the `RUN` step) and the leases its kill was credited to — `qits.lease.id`
  for one, `qits.lease.ids` (comma-separated) for several. Time is boot plus the record's timestamp; a record that
  arrives live is stamped when it arrives, which also corrects the drift a suspended host leaves.
  This boot's id and the last shipped sequence number are kept in `<stateDir>/kernel-log.cursor`,
  so a restart skips what was shipped and a reboot starts afresh.

**WARN at most**: qits-observability opens a stored error issue for every ERROR record, and what the
node did — a workload killed for memory, a container that exited — is the node's news, not the
runner's fault for a person to triage.

**The kernel log is best effort.** It is read from `QITS_SYSTEM_RUNNER_KMSG` (`/dev/kmsg`), which
the runner's container has only where the host has the device: the install line adds `--device
/dev/kmsg:/dev/kmsg:r --cap-add SYSLOG` when `[ -c /dev/kmsg ]` on the host, and a successor keeps
them. An existing target gets them at its **second** runner release after qits-3206: a successor is
started by its predecessor's toolkit, so the first release that knows the device is started without
it. Without the device — an unprivileged LXC, an older runner — the runner logs one INFO line naming
the path and the reason, tries again every 10 minutes without logging again, and docker events are
not affected.

Reading them:

    qits observe query --source _service/qits-target-<id> --filter 'attr.docker.event=die' --since 1h
    qits observe query --source _service/qits-target-<id> --filter 'attr.qits.lease.id=<lease id>' --since 1h
    qits observe query --source _service/qits-target-<id> --filter 'attr.qits.node.record=kernel' --since 1h

### Slot policies

A spec carries an image, an environment, a user and limits — nothing else. Everything below is
fixed in the runner (`SlotPolicy`, every cell asserted by `SlotPolicyTest`):

| | WORKSPACE | DESK | RELEASE |
|---|---|---|---|
| image must start with | `Ack.slotImages.workspace` | `Ack.slotImages.desk` | `Ack.slotImages.release`, as a directory: `…/qits/build-images` admits `…/qits/build-images/<name>:<tag>` |
| user | spec, never 0 | spec, never 0 | spec, never 0 |
| `/claude-home` | credential volume, rw | credential volume, rw | never |
| `/workspace` | work volume (`ws-<rowId>`) | work volume (`desk-<deskId>`) | work volume (`rel-<request>`) |
| caches | `m2` → `/caches/m2`, `pnpm` → `/caches/pnpm` | as WORKSPACE | none |
| `/run/qits-node` | the git routing volume (`node-git`), the lease's user can read it and not write it | as WORKSPACE | never |
| networks | the lease network, + `qits-private` on the platform host | as WORKSPACE | as WORKSPACE |
| resolvers | the node's; qits-dns's VIP first on the platform host (no list there: the lease fails), else `100.96.0.1` first where the node tunnel answers | as WORKSPACE | as WORKSPACE |
| artifacts addresses | the spec's; the lease reads `/run/qits-node/artifacts.env` itself | as WORKSPACE | the node mirror's in place of the spec's, reached from the lease network (qits-3377) |
| `QITS_NODE_GOPROXY` | the spec's | as WORKSPACE | the runner's, with the node's `GOPROXY`; a spec's own dropped |
| `QITS_NODE_GIT_URL` | the spec's; the lease reads `/run/qits-node/gitconfig` itself | as WORKSPACE | `http://<gateway>:47380/git/` while the git routing is written, else none; a spec's own dropped (qits-3377) |
| `/qits-node-git` (qits-3545) | never | never | the entry's repository's objects, read-only, while the mirror holds it; the preparer the whole git mirror (see "The mirror's objects, borrowed") |
| `BUILDKIT_HOST` | never | never | never |
| command | the image's | the image's | the step script, once (see "Release steps") |
| cap-drop ALL, no-new-privileges | no, no | no, no | yes, yes |
| `--init` | no | yes | yes |
| restart | no | unless-stopped | no |
| on ENDED | container removed, work volume kept | as WORKSPACE | as WORKSPACE |

RELEASE (qits-3377, `SlotPolicy.NodeArtifacts`) gets the node mirror's artifacts addresses in its
environment, so it needs no token to read dependencies. It gets no shared cache: a branch build
could plant there what a release then reads; its dependency caches are on the request's own volume
under `/workspace/cache`. It gets no token or client secret from the runner: its environment is the
spec's, plus the cells above. An IMAGE_BUILD lease (qits-3379) is RELEASE's hardening and network
plus the build plane: `BUILDKIT_HOST` and the build network, and the builder the lease dials gets
`100.96.0.1` first too where the node tunnel answers. The CI slot type is removed (qits-4010): an
`estate` lease of it from an older qits-system is dropped, and the `Ack`'s `slotImages.ci` is
ignored.

Every lease is created on the **lease network**
`qits-system-runner-leases-<id8>` (qits-2269, `LeaseNetwork`), a bridge of the runner's own,
owner-labelled, with `com.docker.network.bridge.enable_icc=false` so two leases never reach each
other over it. On docker's default `bridge` a lease's `--dns` servers go straight into its
`/etc/resolv.conf`, and musl's resolver (the `qits` CLI's) asks them all at once — on a tunnel node
the LAN upstream's public answer wins and the request misses the service. On a user-defined network the lease
gets `nameserver 127.0.0.11`, docker's embedded DNS, which asks the `--dns` servers in order — from
the `docker create` on, since the lease network is its `--network`. The runner looks the network up
before every WORKSPACE or DESK `docker create` and makes it only when docker says it
is absent; one docker cannot say about, or cannot make, fails the lease with docker's words — never a
fallback to `bridge`. A running WORKSPACE or DESK lease not on it (one from before) is reported
`resolversStale` whatever its resolvers, with one WARN, until its owner refreshes it through the
generation.

On the platform host — the node's own docker daemon has the `qits-private` overlay — a lease also
joins `qits-private` and gets `--dns <qits-dns VIP>` followed by the runner's upstreams (qits-3261,
`PlatformDns`). The VIP is that of the one swarm service labelled
`qits.platform.deployments.app-name=qits-dns`; the upstreams are the runner's `/etc/resolv.conf`
(its `# ExtServers:` line, else its `nameserver` lines) less loopback, the VIP and every address in
`qits-private`'s own subnets, since docker never ages a former resolver VIP out of that line. This is
the list qits-deployments hands every private service and qits-bootstrap starts the first runner
with. qits-dns answers REFUSED for names outside the platform, so the upstreams must follow it. No
edge is in the list. When any piece is missing the lease FAILS with the reason and one ERROR line:
a lease that resolved platform names elsewhere could not reach them. It waits when docker does not
answer; only "not found" means that the node has no overlay. It is asked at
every create and never hashed into the spec-hash or mounts label, so a running lease is not recreated when qits-dns's VIP moves; it is reported `resolversStale` instead, and its owner
recreates it when it is idle. The runner joins `qits-private` after the `docker create` and before
the `docker start`, and removes the container when that join fails, which fails the lease.

Off the platform host there is no overlay. Where the node tunnel's DNS at `100.96.0.1` answers, a
lease gets that address first and the runner's upstreams after (`NodeTunnel`). qits-gateway holds
`100.96.0.1` and forwards its port 53 to qits-dns's tunnel view, which answers a platform name with
the service's `qits-private` address — routed through the tunnel (`edge.routedCidrs`) — and answers
public names too.

**Stale UDP conntrack entries are cleared when a host-publishing container starts** (qits-3554,
`UdpConntrackSweep`). A container that publishes a UDP port on the host (`-p`, or a swarm
`mode=host` publish, which `docker inspect` shows the same way under `NetworkSettings.Ports`) and is
replaced leaves the entries its old instance opened (source port the published port, source address
on `docker_gwbridge`); peers that keep sending match them and are lost. The runner keeps `docker
events --filter type=container --filter event=start` open, sweeps every running container before
the first stream and after a failed one, and for the host ports of a container's `/udp` keys runs
ONE helper from its own image per slot — at once, after 10 s and after 60 s — whose fixed script
runs `conntrack -D -p udp --orig-port-src <port> -s <docker_gwbridge subnet>` per port. The port
and subnet are checked and passed as separate arguments, never as script text. Bounded: the lowest
16 ports per container (a WARN names the rest), a (port, subnet, slot) already queued is not
queued again, at most 32 slots wait (more are dropped with a WARN), and one container id is acted
on at most once per 10 s. A node without `docker_gwbridge` or
without such a container sees nothing but the inspect. The image carries `conntrack-tools`.

**The node tunnel's binary follows the release** (qits-2385, `NodeTunnelUpdate`). The install line
downloads `/usr/local/bin/qits-node-tunnel` once, at the join; the runner keeps it current. One
minute after its first `Ack` and then every five minutes it asks
`https://network-access.<parent>/network-access/api/nodes/qits-node-tunnel` with its own bearer and
`If-None-Match` naming the host binary's SHA-256: 304 is current. It asks only when its server URL
is `https://system.<parent>` and `<parent>` has three labels or more; otherwise it logs why and sends
nothing. A 200 is staged only when the SHA-256 of its body equals its `ETag`, which must be there;
the helper checks the digest again before the swap. It is staged in the state volume and installed by one helper,
`qits-system-runner-node-tunnel-<id8>` (`docker run --rm --privileged --pid=host --network none`,
the runner's own image): it reaches the host's files through `/proc/1/root`, keeps the old binary as
`.old`, swaps by rename and runs `systemctl restart qits-node-tunnel` through `nsenter -t 1`. The
new binary counts as started when the unit is active with one main PID 3 s and 10 s after the
restart; otherwise the old one goes back, the unit is restarted again, and that digest is not
tried again by this process. The log names both digests and the served release:
`system-runner updated qits-node-tunnel from sha256:<old> to sha256:<new> (qits-network-access
<version>)`. A host without the binary and its unit has not joined: one INFO line, and no more
checks. The restart drops the tunnel for a few seconds.

**A deleted target's node leaves the tunnel** (qits-4390). When the platform deletes the target, the
runner stops its leases and then has the same helper (mode `leave`) run `systemctl disable --now
qits-node-tunnel`; the binary, the key and the unit file stay for a later join. It leaves the tunnel
running when another target's runner is on the node, or when docker does not say. A runner whose
credential was only revoked, as after a token rotation, does not touch it.

**The node's `tunnel.json` follows network-access** (qits-3259, `NodeTunnelFile`). The join writes
`/etc/qits/node-tunnel/tunnel.json` once; after each round above, on a joined node, the runner asks
`https://network-access.<parent>/network-access/api/nodes/<targetId>/tunnel` with its own bearer
(network-access admits it once qits-idp states `context_id` on the runner's token). Any answer but
a valid 200 leaves the node as it is: a 403, a 404, a 409 or no connection is logged once when it
starts, and at DEBUG while it stays. The answer is validated as the access client validates it,
and it may change only `edge.routedCidrs` and `edge.mtu`: a different peer, tunnel address, edge
key, endpoint, tunnel network, DNS address or domain is refused, and such a node joins again with
the install line. An answer equal to the file writes nothing. Otherwise the same helper (modes
`tunnel-read`, `tunnel-install`, `tunnel-restore`) keeps the file as `tunnel.json.old`, swaps the
new one in (0600) and restarts `qits-node-tunnel`; the unit must stay up as for a new binary, or
the old file goes back. When the tunnel's DNS (`100.96.0.1`) answered the runner before the
restart, it must answer again within 60 s, or the runner puts `tunnel.json.old` back and restarts
the unit. An answer put back is not tried again by this process; a put-back whose helper docker did
not run is, first thing in the next round. A helper left under the fixed name is removed before the
next one runs, unless it runs and changes the host: that one may be in the middle of a swap, and is
never removed by force (qits-4383). The restart drops the tunnel for a
few seconds, once per change.

Off the platform host a lease resolves private names through the **node tunnel** (qits-2068,
`NodeTunnel`): where the target's host runs the node tunnel, the runner's container — on `bridge` —
reaches the tunnel's DNS address `100.96.0.1` (qits-gateway, forwarding to
qits-dns). At every create the runner sends one UDP `A` query for the host of its
own server URL (`QITS_SYSTEM_RUNNER_URL`) to `100.96.0.1:53`, waiting one second; only a NOERROR
reply with the query's id counts. Then the lease stays on its run network alone (the lease network), with no extra network, and gets `--dns 100.96.0.1` followed by the runner's own
upstreams, read exactly as above without
`100.96.0.1` itself. Silence, REFUSED or any other answer runs the lease with the node's resolvers,
as before, with a DEBUG line; an answering tunnel and no upstream is the same with a WARN. A lease
that already got qits-dns's VIP is never probed. Nothing of it is hashed into a lease.

The same answer (`NodeTunnel.resolvers()`, qits-2090) is given to the runner's own two
containers, each time asked afresh:

- **The runner's own container**, from its next rollover: the toolkit asks
  `SystemRunnerDomain.successorNetworking()` each time it builds the successor, and each resolver
  becomes one `--dns`. On the platform host (qits-2775, qits-3261) the answer is `PlatformDns`'s,
  the one a lease gets: qits-dns's VIP, then the runner's upstreams, and the network
  `qits-private`. When that list cannot be made there, the successor gets no resolvers and no
  network, with an ERROR line: the toolkit cannot refuse a rollover, and a successor that cannot
  reach its server times out and is removed while the old runner stays. The
  toolkit then creates the successor on its own network, joins it to `qits-private`, and only then
  starts it, logged as `system-runner starts its successor on qits-private, resolvers [...]`.
  Elsewhere it is `successorDns()`, the tunnel's answer, logged as `system-runner starts its
  successor via the node tunnel, resolvers [...]`, and no network. Where neither answers, the
  successor runs with the node's resolvers, as before.
  The PREDECESSOR builds the successor, with its own code. So a release that changes this answer
  takes effect one rollover after it lands: the runner that first carries it was started by the
  old code, and only its own successor gets the new networking. On 2026-11-29 the localhost runner
  rolled to 2026.1129.13729 still on `bridge` alone, and joined `qits-private` at the next release.
- **buildkitd**: asked once per `BuildPlane.ensure`, the list goes in as one `--dns` each right
  after `--network <build network>` and into the builder's stamp — only when it is non-empty, so a
  builder without it keeps exactly the stamp it had and is not recreated by this change. On the
  build network docker's embedded DNS (`127.0.0.11`, the toml's `[dns]`) forwards to those servers,
  so buildkitd and its `RUN` steps resolve private names through the tunnel. The tunnel coming or
  going changes the stamp, and the next image build lease replaces the builder exactly as a bumped image
  does (`docker rm -f`, the state volume kept) — a build in flight on the old builder at that moment
  loses its builder and fails.

The known limits:

- **A lease keeps the resolvers it was created with.** If the tunnel goes down later, every public
  lookup first waits glibc's timeout (5 s) on `100.96.0.1` before it asks the next server, until the
  tunnel is back or the lease is recreated. While the tunnel is up, public names resolve at once
  through the tunnel resolver, which forwards them to its own upstream and relays the answer
  unchanged; glibc asks the node's own resolvers only when that answer is SERVFAIL.
- **The install script's first container has no tunnel resolvers** until its first rollover: it
  is started by the script, not by a predecessor, so it resolves the platform publicly until then.
- **While the tunnel is down**, the runner's own container and a builder started with the tunnel's
  resolvers first wait out a timeout on `100.96.0.1` before they get the public answer — about 5 s
  in the runner's Netty resolver, about 4 s in docker's embedded DNS on the build network — until
  the next rollover or the next image build lease's `ensure` decides without the tunnel.
- **The tunnel's MTU is 1380**, against `bridge`'s 1500: large packets through it rely on path MTU
  discovery.

An IMAGE_BUILD lease gets `BUILDKIT_HOST=tcp://qits-system-runner-buildkitd-<id8>:1234` — **never
the credential volume or the agent caches** — and is joined to the build network with the runner's own `docker network connect` (`BuildPlane.connect`);
a connect that fails removes the container again and fails the lease.

**Every network is joined before the lease starts** (qits-2270): the runner makes the container
with `docker create`, joins `qits-private` and the build network with `docker network connect`,
and only then runs `docker start` — for every type. Every lease is created on the
lease network already, so it has docker's embedded DNS (`127.0.0.11`) from its start; a container on
`bridge` alone has its `--dns` servers in `/etc/resolv.conf` as they are, and musl asks them all at
once, so a private app could resolve to a public address. The builder needs no such step: it runs
on the build network only. WORKSPACE and DESK get `CLAUDE_CONFIG_DIR=/claude-home/.claude`
from the policy; a spec env key the policy owns — `BUILDKIT_HOST`, `HOME`, `CLAUDE_CONFIG_DIR` — is
`FAILED` with a detail naming it. A WORKSPACE lease's work key is `ws-<rowId>`, a DESK lease's
`desk-<deskId>`.

### Release steps

A RELEASE lease (qits-3372, epic qits-3367) runs **one step** of a qits-release request, once, on
the request's work volume, which already holds its checkouts and dependencies. Nothing is cloned
or cleaned up around it.

- **The step**: the spec's environment carries the script as `QITS_RELEASE_STEP`; a spec without it
  is held open for commands (see below, qits-3601). The container's command is fixed by the policy: `/bin/sh -c` a short wrapper
  (`SlotPolicy.STEP_WRAPPER`) that goes to `/workspace`, joins stderr to stdout, and `exec`s `bash
  -c "$QITS_RELEASE_STEP"` (`sh -c` where the image has no bash), as qits-ci-daemon picks its shell.
  The script is read from the environment by the shell, never spelled into the argv.
- **The volume**: work key `rel-<request>`, the volume `qits-system-runner-work-rel-<request>-<id8>`.
  qits-system names it in `estate.workVolumes` from the moment the request holds it, so the runner
  makes it before the first step; it goes only on a purge.
- **The memory**: `limits.memory` exactly as the spec says it. qits-system writes it: the MB the
  lease takes, or 1g for a checkout or dependency step.
- **The result**: the container exits with the script's exit code. The `inventory` reports the
  lease `EXITED` with that `exitCode` (and `oomKilled` when docker says so). The runner never
  starts it again and never removes it while the lease is `RUNNING`, so its log stays readable.
- **The log**: docker keeps it; the owner reads it page by page through qits-system with the
  `docker` frame's `LOG_PAGE` op: `docker logs --timestamps --since <since>`, from `0` when none is
  given, secrets redacted, at most 1 MiB, cut back to whole lines. `truncated: true` means more
  follows: ask again from the last line's timestamp and drop the lines already read (`--since`
  includes that instant). Only stdout is read, which holds stderr too.
- **The end**: the owner ends the lease after it read the last page; the container is removed and
  the volume stays.

The known limits:

- **The log is polled, not pushed.** A live step is followed by asking for pages; each page runs
  `docker logs` over the log from `since` on.
- **The log is docker's.** A node whose daemon rotates logs (`max-size`) keeps only the newest part
  of a long step's log; a line longer than 1 MiB comes cut, as the only line of its page (ask on
  from its timestamp plus 1 ns).
- **A container removed by hand while its lease is still `RUNNING` is run again** at the next
  convergence, as any lease is. A step is only as safe to repeat as its script.

### Commands in a release lease, memory in place, and the preparer (qits-3601)

qits-release runs the steps of one request one after another in **one** container, instead of one
lease per step.

- **Held open**: a RELEASE spec without `QITS_RELEASE_STEP` runs `SlotPolicy.HOLD_WRAPPER` (`cd
  /workspace; exec tail -f /dev/null`).
- **Commands** (`exec` frame, `LeaseExecs`): `START` runs `docker exec -i <lease> sh
  -c …` once. The command, its workdir and its environment come on **stdin** as ASCII lines with
  base64 of the UTF-8 bytes (`@w <workdir>`, `@a <argument>` each, `KEY=<value>` each): never in an
  argv (the host's process list, and the runner's locale would mangle non-ASCII) and never in a
  file. The script exports it, makes
  `/tmp/qits-exec.<execId>/` (0711; `log` 0600, the state files 0644) and starts the command in the
  background as its own process group (`setsid`, else `set -m`), under umask 022. The command's shell writes stdout
  and stderr to `log`, then `<exit code> <oom kills>` to `exit`. The runner keeps the secret values
  in memory only to redact the log, until the lease ends. `STATES` reads the state of the
  commands the frame names (`execIds`; it never lists `/tmp`) from their files (EXITED, CANCELLED, RUNNING, FAILED — a shell that died without an exit
  record). OOM killed is exit 137 while the lease's `memory.events` `oom_kill` rose. `LOG_PAGE`
  answers at most 256 KiB from a byte offset, whole lines, with the next offset and whether more is
  there. `CANCEL` sends TERM to the process group, waits 10 s, then KILL. Only into a RUNNING RELEASE lease of the estate, named by its
  lease id.
- **Who a command runs as**: the container's user, always. Repository code is trusted (owner
  ruling 2026-12-09), so a request's lease may take a secret, and the preparer sees the whole
  release work volume. A command for a request (the frame's `workVolume`, `rel-…`) runs in
  `/work/<work key>` by default, in the preparer and in the request's own lease alike; one for no
  request runs in the preparer's `/tmp`. qits-system, not the runner,
  limits how many run at once.
- **Redaction fails closed**: a page is read with the longest secret's length before and after it
  (in base64, so its bytes are exact), every secret found is replaced with `***`, and a page never
  ends inside one, so a secret split across pages, or a cursor inside one, never shows any of it.
  A `LOG_PAGE` whose `secretEnv` is true or absent, for a command this runner did not start (it
  restarted), is refused: the values to hide are gone.
- **Secrets as files** (qits-3510): a `START` whose frame has `secretFiles: true` sends each
  variable `SecretKeys` names secret as an `@s KEY=<value>` line. The script writes it to
  `/dev/shm/qits-exec.<execId>/<KEY>` (directory 0700, file 0400, by the shell's builtin `printf`),
  unsets `KEY` (the container's own value too) and exports `<KEY>_FILE` instead, so the value is in
  no process's environment or argv, the script's own included. It refuses with exit 73 (`REFUSED`,
  nothing started) when `/dev/shm` is not a tmpfs, by the longest mount point in `/proc/mounts`
  above it. The command's shell removes the directory when the command ends, `CANCEL` when it
  cancels. A frame naming both `KEY` and `KEY_FILE` is refused. Absent or false: every variable
  exported, as before.
- **Memory in place**: an entry's `memory` (docker's size format) replaces the spec's limit at
  create, and on a running container the runner applies it with `docker update --memory <m>
  --memory-swap <2m>` when docker reports another limit. It is not in the spec hash, so nothing is
  recreated. The inventory reports the container's limit as `memoryLimitBytes`.
- **The preparer**: an entry with `role: PREPARER` is one standing RELEASE lease per target. Its
  policy (`SlotPolicy.PREPARER`) is RELEASE's, but it mounts the target's release work volume
  `qits-system-runner-release-work-<id8>` whole at `/work`, restarts unless stopped, and runs
  `PREPARER_WRAPPER`: its `QITS_RELEASE_STEP` in `/work`, or held open for commands.
- **Bound request volumes** (`ReleaseWork`): a request's work volume that the estate holds is made as a local volume bound to `<release work>/<work key>` (`type=none,o=bind`).
  Two root helpers from the runner's own image make it: one makes the directory (0777, never through
  a symlink) and keeps `/work` root's and 0755, so the preparer cannot swap a request's directory
  for a link; the next mounts the bound volume once, which creates it, labelled. A request's lease
  mounts it at `/workspace` and again at `/work/<work key>` (`SlotPolicy.workAlias`): git writes
  absolute paths into a worktree's links, so a worktree the preparer made at `/work/<work key>/…`
  works in the request's container only at that same path. The second mount is not in the mounts
  hash, so no running lease is recreated for it; a lease made by an older runner lacks it until
  its next create. The kernel shows the request its own directory alone. A purge removes
  the volume, then the directory with a third helper. That directory is not made again
  while the helper still deletes, and what it left is removed first (qits-4383). A request volume is
  bound whether or not a preparer runs at the time: while it is replaced (qits-3956), and on a node
  whose first preparer is yet to come (qits-4724). A volume made in such a gap once stayed plain, and
  the preparer refused every command of its request for good. Plain are only the volume of a lease
  the estate holds no volume for, on a node where none was bound yet. A runner that does not know
  its own image yet makes none until it does. A plain one made earlier stays plain and the preparer does not see it. Why this and not a
  volume subpath: subpath needs Docker 26 on every target and is not in the driver; mounting
  docker's volume directory into the preparer would show it every volume on the host.
- **The git store read-only** (qits-3510): a request lease whose spec says `mountPolicy:
  GIT_READ_ONLY` keeps its work volume read-write at `/workspace` and `/work/<work key>`, and
  mounts a second bound volume `qits-system-runner-work-<work key>-git-<id8>` (device `<release
  work>/<work key>/git`) read-only over both, at `/workspace/git` and `/work/<work key>/git`
  (`SlotPolicy.gitViews`, `VolumeView.readOnly`). At each such create the directory helper makes
  `<work key>/git` (0777, never through a symlink), so the bind source is there before the container
  is; a request without the policy gets no `git` directory. The policy is refused on the preparer,
  which writes the store, on every other type, and on a request without a preparer (its plain work
  volume has no git directory): never run with a writable store instead. It is in the spec hash
  (the owner's) and in the mounts label only when set. The git volume is never a work volume of its
  own (not in the inventory, never purged by name); a purge removes it before the directory. The
  runner announces `releaseIsolation: true` in its `Hello` capabilities.

Values end with no newline: a value's trailing newlines are dropped. A command's process
environment is readable by other processes of the same user in that container; that is accepted
(owner ruling 2026-12-09).
- **No image builds**: a RELEASE lease has no build plane and no `BUILDKIT_HOST`.
- **No caches**: the request's volume holds its dependencies; nothing of the node's is shared.
- **Dependencies through the node mirror** (qits-3377): a step gets no token, and the platform's
  registries answer 401 without one. So while `artifacts.env` is written (the mirror healthy and
  reached from the lease network), a RELEASE lease created then gets the node's
  `QITS_MAVEN_REPOSITORY_URL`, `QITS_MAVEN_CENTRAL_URL`, `QITS_MAVEN_GOOGLE_URL`,
  `QITS_NPM_REGISTRY_URL`, `QITS_NPM_PROXY_URL` and `GOPROXY` in place of its spec's (only those the spec sets), and
  `QITS_NODE_GOPROXY` with `GOPROXY`; a spec's own `QITS_NODE_GOPROXY`
  is dropped. While the mirror routes none, the lease keeps the spec's addresses.
- **Git through the node mirror first** (qits-3377): while the git routing (`gitconfig`) is written
  — the mirror's git part healthy and reached from the lease network — a RELEASE lease created then
  gets `QITS_NODE_GIT_URL=http://<gateway>:47380/git/`; otherwise none. The release checkout
  fetches most objects from there without a credential, then the rest from githost with its step
  token. The mirror is read-only and unauthenticated, so the address carries no secret.
- **The mirror's objects, borrowed** (qits-3545): a lease entry may name the repository it is for,
  `repository: {projectId, name}`. qits-system sends one only on a RELEASE lease and only of the
  lease's own project. The node git mirror keeps each repository as a bare mirror at
  `<projectId>/<name>.git` in its state volume (`qits-system-runner-mirror-state-<id8>`). The runner
  then mounts, read-only, with no write path to the mirror:

  | lease | what | where | variable |
  |---|---|---|---|
  | a request's own (names a repository) | `<projectId>/<name>.git/objects` alone, by `volume-subpath` | `/qits-node-git/<projectId>/<name>.git/objects` | `QITS_NODE_GIT_OBJECTS` |
  | the preparer | the whole state volume | `/qits-node-git` | `QITS_NODE_GIT_MIRROR` |

  So one path, `/qits-node-git/<projectId>/<name>.git/objects`, names the objects in both
  containers: the line to write into the request's own `objects/info/alternates`. A request's lease
  gets its mount only when the `Ack`'s git option is on, docker is 26 or newer (`volume-subpath`
  needs Engine 26.0), and the mirror holds the repository (`docker exec <mirror> test -d …`); the
  preparer while git is on and the state volume exists. Otherwise nothing, and the variable is
  absent: the checkout then fetches everything, as before. Neither is made while the `Ack`'s git
  option is on and the runner has not routed git through the mirror yet (qits-4030,
  `NodeGitObjectsView.waits`): right after a runner start or during a mirror replacement the mirror
  cannot say what it holds, and a request's container made then went without the mount while the
  preparer's checkout made its store borrow anyway. The lease is `STARTING`, naming the mirror, and
  the routing converges the estate again. A request's lease that names a repository and gets no
  mount says why in one log line. Decided at the create and never hashed,
  so a running lease keeps what it was created with: a request whose lease was made before the
  mirror held its repository has no mount even though the preparer sees it. A step must check that
  the alternates path exists in the container it runs in, and copy what it needs into its own store
  when it does not (the mirror's reset removes the volume; a `git fetch --prune` can drop objects).
  A spec's own `QITS_NODE_GIT_OBJECTS` and `QITS_NODE_GIT_MIRROR` are dropped. A git reset waits,
  touching nothing, while any container but the mirror mounts the state volume: a request's lease
  until it ends, the preparer until the target stops offering release memory.

### Legacy adoption

A lease may carry `adopt{container, volume}`: the retired runner's container and work volume it
takes over. Only names matching the retired runners' own patterns are accepted
(`LegacyAdoption`):

- WORKSPACE: `^qits-workspaces-runner-ws-[0-9]+-[0-9a-f]{8}$` (the workspace row id, a plain
  decimal `long`, never a uuid)
- DESK: `^qits-projects-desk-runner-desk-[0-9a-f-]{36}-[0-9a-f]{8}$`
- RELEASE and IMAGE_BUILD: none — no retired runner ever held them, so any `adopt` on them is refused

Before the lease starts, the runner stops and removes that container (if present) and mounts that
volume as `/workspace`. It never creates such a volume, removes one only on a `purges` entry, and
fails any other name with `adopt name not allowed`.

## Installing a target (for the person at the machine)

A target is **one docker container**: the static `qits-system-runner` binary in the image
`registry.qits.<domain>/qits/qits-system-runner:<version>`, started with docker's own restart
policy (`unless-stopped`) and the host's docker socket mounted so it can start leases. No service
to install, no binary on the host. It is never on the platform's internal network: it reaches the
platform through its public names — or, where the host runs the node tunnel, its leases, its
builder and (from its first rollover) the runner itself resolve the private names through it (see
the node tunnel above).

### What you need

- **Linux on x86-64** with **Docker** installed and running.
- **Outbound HTTPS** to the platform's domain (`system.qits.<domain>`, `idp.qits.<domain>`,
  `registry.qits.<domain>`). **No inbound port** is ever opened.
- **root**, or a user in the `docker` group — the install line uses `sudo`.
- Disk for the leases: their work volumes, the caches and the workspace and project-agent images.

### Install

The one line from the system targets page — qits-runner-toolkit's `InstallScript`, served at
`GET /system/api/targets/install.sh`:

    curl -fsSL -H 'Authorization: Bearer qits_tok_…' https://system.qits.<domain>/system/api/targets/install.sh | sudo env QITS_SYSTEM_RUNNER_URL=https://system.qits.<domain> QITS_SYSTEM_RUNNER_ID=<id> QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN=qits_tok_… QITS_SYSTEM_RUNNER_SLOTS=<slots> sh

The page passes `QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME`, `_M2_VOLUME` and `_PNPM_VOLUME` through when
set. Treat the line as a secret until the runner has registered. The script replaces any earlier
install of this target (a container labelled `qits.system.runner.process=<id>` — **never a lease**)
and starts `qits-system-runner-<id8>-<version>` with the docker socket and the state volume
`qits-system-runner-state-<id8>` mounted at `/var/lib/qits-system-runner`.

On the **platform host** the line sets

    QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME=qits_shared_dot_claude QITS_SYSTEM_RUNNER_M2_VOLUME=qits_shared_m2 QITS_SYSTEM_RUNNER_PNPM_VOLUME=qits_shared_pnpm

so the target's one credential volume is the one the admin workspaces and qits-workspaces'
transcript archive already use. Every other target gets its own derived volumes.

**The choice is recorded and outlives a reinstall** (qits-2088). At every start the runner writes
the three it resolved to `node-volumes.json` in the state volume — `{"credential": <name or null>,
"m2": …, "pnpm": …}`, null being its own derived volume — and a variable that is unset or blank
means what that record holds. So a rotate-token line, which carries only the url, the id, the
registration token and the slots, keeps the external volumes the first install named, and the
leases running on them are not recreated. A variable set to a name wins and is recorded; set to
exactly `-` it switches back to the runner's own volume (recorded as null). A record that cannot be
read, or that holds something other than a volume name or null, refuses the start (exit 2) naming
the file. Neither a switch nor a reset removes a volume; that stays the decommission's job. The
start's log names each volume and where it came from (`env`, `recorded`, `own`).

### Signing in

`qits targets sign-in` needs no shell on the node (qits-1593): the server sends `signIn`, and the
runner runs the harness's own login in the probe image against the credential volume (for claude
with the hand-over on, a throwaway volume instead — see "The Claude login lives in qits-egress") —
`docker run --rm -i --name qits-system-runner-sign-in-<harness>-<id8> --user 1000 --entrypoint
claude … auth login` (kimi: `--entrypoint kimi … login`) — relaying the url (and kimi's user code)
as `signInProgress` and writing the code a `signInCode` carries to claude's stdin. An already
logged-in claude succeeds at once. One sign-in per harness at a time; ten minutes, then EXPIRED.
After SUCCEEDED the login probe runs and sends `loginState`.

Claude reads PRESENT only when it is logged in **and** its first-run keys (onboarding, the
`/workspace` trust dialog, the upsells, `theme`/`tui`) are in `.claude/.claude.json` and
`.claude/settings.json`; the probe and a successful sign-in merge in the ones that are absent and
never overwrite one that is set (`ClaudeFirstRun`). The keys are not login state (qits-2088): the
probe merges them into a signed-out volume too (it still reads ABSENT), and the runner makes sure of
them before every WORKSPACE or DESK lease container is created — in the probe image when it is on
the node, else the lease's own — so no agent lease starts on an unseeded volume. A merge that fails
there is logged and never fails the lease.

By hand, `loginState.volume` names the credential volume; the targets page renders the login
command from it, so it can never name another volume:

    docker run --rm -it --user 1000 --entrypoint claude -v <volume>:/claude-home -e HOME=/claude-home -e CLAUDE_CONFIG_DIR=/claude-home/.claude <probeImage>

Kimi's has the same shape with `--entrypoint kimi … login`.

### The Claude login lives in qits-egress

Since qits-2665 the node's Claude login is **held by qits-egress, not by the credential volume**.
Agent containers' Claude Code reaches Anthropic through qits-egress (the image's egress hook),
which injects the real login and answers its refreshes; the volume keeps only a placeholder —
both tokens `qits-egress-placeholder`, both expiries 2100-01-01, the login's scopes, subscription
type and tier copied — which is not a secret. `.claude.json` is never touched.

**The hand-over**, on every claude login-probe tick, when the volume holds a real login:

1. `.credentials.json` is read through a throwaway `qits-system-runner-claude-credential-<id8>`
   container (the probe image, user 1000, the probe's mounts), with the file's SHA-256. Missing,
   or already the placeholder: nothing to do. A login whose `expiresAt` is not more than 2 h ahead
   waits for a later tick: Claude Code refreshes — rotating the refresh token — near expiry.
2. **The guard.** Every container on this docker host that mounts the credential volume, **running
   or stopped** (`docker ps -a --filter volume=<credential>`, DIRECT workspaces on the platform
   host included), must run an image — by the image id it was created from — labelled
   `eu.wohlben.qits.egress-hook=1`, **and** hold a platform trust anchor: `docker exec <c> sh -c
   'test -s /etc/ssl/qits/anchors.pem && grep -q … BEGIN CERTIFICATE …'` exits 0. A hooked image
   without an anchor keeps its hook off and talks to Anthropic directly (the outage of
   2026-11-26), and so does an unhooked one: after the rewrite either would send only the
   placeholder and get a 401. A stopped container's anchor cannot be asked, so a stopped container
   blocks whatever its image — start it or remove it. One container failing — or a docker call that
   fails — holds the hand-over back: an INFO line names the containers, and the next tick asks
   again. A node that keeps waiting on an old container needs that container recreated or removed.
3. `PUT https://egress.qits.<domain>/egress/api/claude-credential?mode=adopt` with the runner's own
   bearer (`qits:target-runner`); the URL derives from `QITS_SYSTEM_RUNNER_URL` as qits-network-access's
   does. `204` (stored) and `409` (one is held already — the first adoption wins) both mean
   qits-egress holds a login; anything else is a WARN and the file stays as it is.
4. **The file is read again** before the rename. If its tokens are no longer the ones sent
   (compared by a SHA-256 of them — Claude Code refreshed meanwhile), the new login goes to
   `PUT …?mode=replace` and the file is read again; after three rounds that each found it changed,
   a WARN, and the real file stays this tick.
5. The file is rewritten to the placeholder: a temp file beside it, `chmod 600`, a rename — and the
   rename happens only while the file's SHA-256 is still the one the last read saw (checked in the
   same container right before it); otherwise that round counts as changed.

A placeholder Claude Code has written over (its blanked access token after a failed refresh) is
put back whole, with no PUT.

**Signing in** with the hand-over on, `claude auth login` runs against a fresh throwaway volume,
`qits-system-runner-claude-sign-in-home-<id8>`, never the credential volume. On exit 0 its
`.credentials.json` goes to `PUT …?mode=replace`; only on `204` does the credential volume get the
placeholder, and the throwaway volume is removed whatever happened. A refused PUT fails the
sign-in with its reason — the real login is never written to the shared volume. "Already signed
in" is qits-egress holding a login with no refresh error. Kimi is unchanged.

**The login state.** While the volume holds the placeholder, `claude auth status` says yes whatever
qits-egress holds, so claude's `loginState` follows `GET …/claude-credential` instead: PRESENT when
`held` and no `lastRefreshError`, ABSENT otherwise (the error is logged — `loginState` has no field
for it), UNKNOWN when qits-egress does not answer.

Nothing of a real login is ever logged: not the file, not a token, not a request body.

**The kill switch** is `QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER=false`: no hand-over, a claude sign-in
writes its login onto the credential volume, and the login state is `auth status`'s — the runner
from before qits-2665. A server URL from which no qits-egress URL derives means the same.

### Updating

Nothing to do: the toolkit's `Upgrade` / `Retire`, on every target, the platform host included.
qits-system pins the runner version it hands out (the version of the `qits-system-runner-protocol`
jar it compiles against). **An update never stops a lease**: the successor starts at once and adopts
the running leases by their label. **The runner pulls before it drains** (qits-4786): it keeps serving
while it pulls the new image, so a pin to an image that cannot be pulled costs it no work and the pull
is only retried; once the pull succeeded it sends `upgradeReady{version}`, drains, and starts its
successor when quiescent. It announces this as `pullsBeforeDrain: true` in its `Hello`.

### The node namespace

`<id8>` is the target id's first eight characters.

| What | Name | Labels |
|---|---|---|
| the runner | `qits-system-runner-<id8>-<version>` | `qits.system.runner.process=<id>`, `qits.system.runner.version=<version>` |
| its state | volume `qits-system-runner-state-<id8>` | — |
| a lease | container `qits-system-runner-lease-<leaseId>-<id8>` | `qits.system.runner=<id>`, `qits.system.runner.lease=<leaseId>`, `qits.system.runner.slot-type=<type>`, `qits.system.runner.spec-hash=<hash>`, `qits.system.runner.mounts=<hash of its volumes>` |
| a work volume | `qits-system-runner-work-<workKey>-<id8>` (`ws-<rowId>` / `desk-<deskId>` / `rel-<request>`), made for a lease or from `estate.workVolumes` | `qits.system.runner=<id>`, `qits.system.runner.work-key=<workKey>` |
| the credential volume | `QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME` (external: must exist, never created or removed), else `qits-system-runner-dot-claude-<id8>`, created at the `Ack` | `qits.system.runner=<id>` (external: none) |
| the agent caches | `…_M2_VOLUME` / `…_PNPM_VOLUME`, else `qits-system-runner-m2-<id8>` / `qits-system-runner-pnpm-<id8>` | as the credential volume |
| the login probe | container `qits-system-runner-login-probe-<id8>` (`--rm`) | `qits.system.runner=<id>` |
| the first-run keys | container `qits-system-runner-first-run-<id8>` (`--rm`) | none — the reconcile removes owner-labelled containers; a teardown item |
| a sign-in | container `qits-system-runner-sign-in-<harness>-<id8>` (`--rm -i`) | none, likewise |

| the removed CI caches | `qits-system-runner-ci-git-<id8>`, `-ci-daemon-`, `-ci-m2-`, `-ci-pnpm-` and `-ci-gomod-`, from runners before qits-4010: no lease mounts them, and the runner removes each once no container uses it, never forced (qits-3463, qits-4010) | `qits.system.runner=<id>` |
| the builder | container `qits-system-runner-buildkitd-<id8>` (`--privileged`, `--restart unless-stopped`, `--memory` the node's release memory, else `_BUILDER_CONCURRENT_BUILDS` × 8 GiB), on the build network | `qits.system.runner.buildkitd=<stamp>` — **not** the owner label, which the reconcile removes by |
| the build network | bridge `qits-system-runner-build-<id8>` | `qits.system.runner=<id>` |
| the lease network | bridge `qits-system-runner-leases-<id8>` (`enable_icc=false`), every WORKSPACE and DESK lease's at `docker create`; a teardown item, after every container | `qits.system.runner=<id>` |
| the builder's state | volume `qits-system-runner-buildkitd-state-<id8>` | `qits.system.runner.buildkitd=state` |
| the node mirror | container `qits-system-runner-mirror-<id8>` (`--network host`, listening on the lease network's gateway at port 47380 and, while images is on, on the build network's gateway at port 47381, `--restart unless-stopped`, `--memory` 512 MiB), while the `Ack`'s `nodeMirror.git`, `nodeMirror.artifacts` or `nodeMirror.images` is true | `qits.system.runner.mirror=<stamp>` — **not** the owner label, as the builder |
| the node mirror's state | volume `qits-system-runner-mirror-state-<id8>` at `/var/lib/qits-mirror-node` while git is on, kept when the option goes off; removed by a git reset (qits-3021) | `qits.system.runner.mirror=state` |
| the node mirror's artifacts cache | volume `qits-system-runner-mirror-artifacts-<id8>` at `/var/lib/qits-mirror-node-artifacts` while artifacts is on, kept when the option goes off; removed by an artifacts reset (qits-3004) | `qits.system.runner.mirror=artifacts` |
| the node mirror's image cache | volume `qits-system-runner-mirror-images-<id8>` at `/var/lib/qits-mirror-node-images` while images is on, kept when the option goes off; removed by an images reset (qits-3005) | `qits.system.runner.mirror=images` |
| the git routing volume | `qits-system-runner-node-git-<id8>`, created at the `Ack` with the other node volumes, holding `gitconfig` and `artifacts.env` (qits-3004); every WORKSPACE and DESK lease mounts it at `/run/qits-node` | `qits.system.runner=<id>` |
| the routing file's writer | container `qits-system-runner-node-git-write-<id8>` (`--rm`, `--network none`, the runner's own image); `-<n>` after it while one that timed out may be left (qits-4386) | none — a teardown item; `qits.system.runner=<id>` on a `-<n>` one |
| the mirror's reachability probe | container `qits-system-runner-mirror-probe-<id8>` (`--rm`, on the lease network, the runner's own image, `wget`); `-<n>` as the writer | as the writer |

Never `qits-buildkitd` or `qits-buildkitd-state`: those are qits-containers' platform builder and
its volume, on the same docker on the platform host. No build-plane name is configurable.

### The build plane

`BuildPlane`, ported from qits-ci-runner-daemon. Started on the **first image build lease**, not
at boot, and re-checked on every later one: the network and the state volume made, the builder run
(its image pulled in the background when absent, the lease `STARTING` meanwhile) or started, or replaced when its **stamp** — a hash of the image, the
rendered `buildkitd.toml`, the bootstrap, the state volume and the memory cap — moved; the state volume rides
across. The builder runs under `--memory` the node's release memory, the `Ack`'s `builderMemory` MB
(qits-3957), else `_BUILDER_CONCURRENT_BUILDS` × 8 GiB (qits-2503), no `--memory-swap`: a node's
release memory is one budget, qits-system charges each image build its MB of it, and the builder may
take all of it. `_BUILDER_CONCURRENT_BUILDS`, when set, caps it at that many 8 GiB builds. The builds an image build lease sends it — a native-image `RUN` takes up to 8
GiB, more than the lease's own cap — run in its cgroup, not the lease's, so the cap is what placement can count. It
is derived, with no setting of its own, and its arrival in the stamp replaced every builder once.
A stale builder is never replaced while an image build lease is on the build network (qits-2260) —
it is replaced at the first one that finds none — but a **raised** cap is applied to it in place
(`docker update --memory <cap> --memory-swap <swap>`, swap keeping docker's ratio), so a build that
needs the new cap does not wait for a gap; a lower cap is never applied in place, and the builder
stays stale (its stamp label cannot be updated) until that gap replaces it. A container under the builder's name without the stamp label is somebody else's: the
lease fails and the container is left alone. The toml bounds the worker (`max-parallelism` —
`_BUILDKIT_MAX_PARALLELISM` when set, else the runner's own slot total — it only sets how far a
build fans out, since placement bounds how many builds run; GC at 72h / 20 GiB) and carries one `[registry."host"]` table per
host: the environment's `_BUILDKIT_HTTP_REGISTRIES` (`http = true`) and
`_BUILDKIT_REGISTRY_MIRRORS`, with the `Ack`'s `registryMirrors` merged over the latter per source
host. While the `Ack`'s `nodeMirror.images` is on and the node mirror has read the build network's
gateway (qits-3005), the merged list puts the node's image cache **first** for each host it can
serve and keeps every entry after it as the fallback — `registry.qits.<d>` → `<gw>:47381/r`, each
`X=mirror.qits.<d>/<slug>` gets `<gw>:47381/m/<slug>` before it (`docker.io`, `quay.io`,
`registry.access.redhat.com`), `mirror.qits.<d>` → `<gw>:47381/m` — and `<gw>:47381` joins the
http registries. Both hosts come from the `Ack`'s `nodeMirror.registryUrl` and `imageMirrorUrl`,
never from a domain written here. It is not gated on the cache's health: BuildKit tries a host's
mirrors in order and then the host, so a dead cache falls through to exactly today's entries, and
BuildKit gives a mirror pull and resolve only, so pushes still go to the registry. The changed toml
moves the stamp, and the builder is replaced under the idle-only rule below like any registry
change; with images off the toml is today's, byte for byte. The builder runs through the runner's docker process seam, not the driver: `ContainerSpec`
cannot say `--privileged`, and the driver's `runBuildkitd` always names `qits-buildkitd`. There is
no host CA bundle mount (the CI runner's in-container behaviour). At decommission the builder, the
network and the state volume are the domain's teardown items, removed in that order after the lease
containers.

The builder's width is as many 8 GiB builds as its cap holds, at least one (qits-3957): four on a
40000 MB node, one on a 13000 MB laptop, capped by `_BUILDER_CONCURRENT_BUILDS`; one on a node that
offers no release memory unless that is set. The runner reports it as `node.builderConcurrentBuilds`,
and placement bounds the image builds on the target by it.

Health: `buildkit` fails on a stopped builder or a foreign container under its name, and is ok
while no image build lease ever needed one. A stale stamp is ok too, with `data.stale: true`
(qits-2090): the next image build lease replaces the builder, and a failure would quarantine the
target, so it would never be granted that lease. The stamp moves with an image bump, a changed memory cap (release memory or `_BUILDER_CONCURRENT_BUILDS`) and whenever the node tunnel comes or goes.
Its `data` carries the builder's own `resolvers` alongside `configuredStamp`, so an operator can see whether the node tunnel's is in effect. `network`
is ok while missing only when no builder exists. Both are read-only. There is no uid/gid range
check: a host whose user namespace maps fewer than the full 32-bit id space is not unhealthy for it
(qits-1576). `resolvers` (qits-2090) never probes anything: it is always ok, and its `data.own`
lists the runner's own `resolv.conf` `nameserver` addresses, in order — the resolvers this runner
itself, not its builder, uses — so `100.96.0.1` showing there confirms the node tunnel is in effect
for the runner too.

### The node mirror

`NodeMirrorPlane` (qits-3003, qits-3004). A target whose operator turned `gitMirror` on gets a
read-only git mirror of the whole estate on its own node, so a workspace clones and fetches from the
node rather than across the platform link from githost; one whose operator turned `artifactsMirror`
on gets a read-through cache of qits-artifacts and qits-mirror on its node, so builds there resolve
maven, npm and go packages from the node (qits-3004); one whose operator turned `imageMirror` on
gets a pull-through cache of the platform registry and image mirror in front of the node's builder,
so an image build's `FROM` layers come from the node (qits-3005). One container serves every
option. The
mirror itself is qits-mirror-node-daemon's image;
the runner only runs it and points the leases at it. The `Ack` says what is wanted
(`nodeMirror`, see "The conversation"), so turning the option on or off needs no reinstall and no
new install line: qits-system re-sends its `Ack`, and the runner converges at once.

- **On** (`git`, `artifacts` or `images` true, in any combination): the container `qits-system-runner-mirror-<id8>` runs the `Ack`'s image under
  `--restart unless-stopped` and `--memory` 512 MiB, with `--network host`, its state volume at
  `/var/lib/qits-mirror-node`, and the environment `QITS_MIRROR_NODE_CLIENT_ID`, `_CLIENT_SECRET`,
  `_TOKEN_URL`, `_GITHOST_URL`, `_EVENTS_URL`, `_PROJECTS_URL`, `_DATA_DIR=/var/lib/qits-mirror-node`,
  `_BIND_ADDRESS=<gateway>` and `_PORT=47380` — git's three URLs, `_DATA_DIR` and the state volume
  only while git is on. While artifacts is on it also gets `QITS_MIRROR_NODE_GIT=<git>`,
  `_ARTIFACTS=true`, `_REGISTRY_URL`, `_MIRROR_URL` and
  `_ARTIFACTS_DIR=/var/lib/qits-mirror-node-artifacts`, with the artifacts volume there. A git-only
  mirror's environment is exactly the one before qits-3004 (the image defaults to git on, artifacts
  off), so its stamp holds across the runner upgrade. While images is on (qits-3005) it also gets
  `QITS_MIRROR_NODE_GIT=<git>`, `_IMAGES=true`, `_REGISTRY_URL` (shared with artifacts),
  `_IMAGE_MIRROR_URL`, `_IMAGES_BIND_ADDRESS=<build gateway>`, `_IMAGES_PORT=47381` and
  `_IMAGES_DIR=/var/lib/qits-mirror-node-images`, with the image cache volume there; the build
  gateway is read like the lease one from `qits-system-runner-build-<id8>`, the network made first
  the builder's own way (`BuildPlane.ensureNetwork`) when no image build has made it yet. buildkitd is on
  that network and is the image cache's only client. It listens only on the gateway addresses. **Not on the lease network itself**: that bridge has `enable_icc=false` (qits-2269), which
  drops traffic between two containers on it, while a lease reaching its own bridge's gateway is
  traffic to the host, which it allows. The gateway is the first IPv4 of `docker network inspect
  --format '{{range .IPAM.Config}}{{.Gateway}} {{end}}' qits-system-runner-leases-<id8>`, read at
  every `Ack` and every look (the network made first when absent); none, no mirror. On the host
  network it has no alias and no `--dns`: it resolves with the host's resolver. Its image is pulled
  off the converge lock, on the plane's own thread.
- **The stamp** `qits.system.runner.mirror` hashes the image, the environment — the client secret
  only as its own SHA-256, so the label, which any `docker inspect` shows, never carries it; the
  bind addresses and ports with it, the option flags and the URLs too — the network, the
  memory cap and the volumes mounted. A change to any of them, a moved gateway or an option turned on
  or off included, replaces the container; the volumes ride across.
- **Off** (`git: false` without `artifacts` or `images`, or an `Ack` without the key — every server
  before qits-3003): the container is stopped and removed, and every volume stays, so turning an option on
  again does not fetch everything again. Turning one option off while the other stays on replaces
  the container without that option's volume and keeps the volume (owner ruling, qits-3021). Only
  that option's reset (below) removes its volume, and only the decommission removes all of them and
  the routing volume.
- **A reset** (qits-3021, qits-3004, qits-3005) drops one option's cache on demand, the option on or off: to
  free the disk after turning it off, or to make a broken or stale cache start afresh. The `Ack`'s
  `nodeMirrorResets.git`, `.artifacts` and `.images` are generations qits-system raises on each ask (`POST
  /system/api/targets/{id}/node-mirror/reset`) and repeats in every `Ack`, so a node that was
  offline when it was asked resets at its next one. A generation newer than the one applied, in
  order, each step only once the one before it succeeded: both routing files are emptied and new RELEASE
  leases get the platform's URLs again (leases read from the platform before the mirror, which
  serves both options, goes away), the container is stopped and removed, the option's own volume is
  removed (absent counts) — the state volume for git, the artifacts volume for artifacts, the image
  cache for images, never another one — and the generation is recorded in
  `<stateDir>/node-mirror-resets.json` (`{"git": <n>, "artifacts": <m>, "images": <k>}`,
  `artifacts` and `images` left out at 0, so an older file reads them as 0; a temp file moved over
  it) — the runner's own state volume, never the one it
  deletes, so a restart, an upgrade or a reinstall does not reset again. A failure records nothing
  and is tried again at the next look (one WARN per generation); so is a container of somebody
  else's under the name. The ordinary converge follows: with either option on, a fresh volume and
  container, which start from nothing, and each routing returns once that mirror is healthy and
  reachable. The
  routing volume is never removed: running leases mount it. An absent record is generation 0, so a
  reset asked before the runner understood resets is applied once it does; an unreadable one counts
  as 0 too, since a rebuilt cache is cheaper than a reset that never happens.
- A container under the mirror's name without the stamp label is somebody else's and is left
  alone, on and off.
- The `Ack`'s `githostUrl` must be an `https` URL of host, port and plain path characters — it goes
  into a git config file every lease reads — and every other key git needs must be there; with
  artifacts on, `registryUrl` and `mirrorUrl` must be plain `https` URLs too, and with images on
  `registryUrl` and `imageMirrorUrl`. A `goModulePrefix`, when sent with artifacts on, must be a Go
  module path such as `qits.example.org` (the mirror refuses to start on any other). One that is not
  runs no mirror (one WARN per `Ack` that says so) and routes nothing.

**The routing file.** The runner keeps `gitconfig` in the git routing volume, which every
WORKSPACE and DESK lease mounts at `/run/qits-node` and the workspace image's
`/etc/qits-gitconfig` includes (`[include] path = /run/qits-node/gitconfig`). While git is on,
the mirror container's own health check says `healthy` (the image's `HEALTHCHECK` probes the
mirror's `/ready`, every part that is on) **and** a probe from the lease network reached its git
part — `/ready/git` while artifacts is also on, so a broken artifacts part never withdraws a
healthy git one; plain `/ready` while artifacts is off (qits-3004), byte-identical to before it,
so a mirror image that predates qits-3004 — which answers `/ready/git` with a 403 — still routes a
git-only node when the runner rolls out ahead of the image's own pin — it holds

    [url "http://<gateway>:47380/git/"]
    	insteadOf = https://githost.qits.<domain>/git/
    [url "https://githost.qits.<domain>/"]
    	pushInsteadOf = https://githost.qits.<domain>/

so clones and fetches go to the mirror, and the runner never redirects a push. Git
applies `insteadOf` to pushes too, so the base's host root gets an identity `pushInsteadOf`: a
push keeps its URL. That root is shorter than any `<base>/git/` push rule a container sets itself,
and git takes the longest matching prefix, so a container's own rule wins and a container without
one pushes to its origin. The probe is one `docker run --rm --network qits-system-runner-leases-<id8> --entrypoint wget`
of the runner's own image (busybox, `-q -O /dev/null -T 5 http://<gateway>:47380/ready/git` or
`.../ready`, non-zero on anything but a 2xx): it proves what the container's own health check cannot, that a lease gets
through to the host address — a host firewall could stop it. A success is kept per stamp and
gateway; a failure is asked again at the next look, and the mirror is probed afresh after it was
unhealthy or replaced. Otherwise — off, not ready yet, `starting`, `unhealthy`, stopped, not
reachable — the file is empty, so a
mirror that dies sends every fetch back to githost within one look (15 s). It is checked at every
`Ack` and every look, and written only when what it should hold differs from what this process last
wrote, and once after each start (the process cannot know what an earlier one left there). The write
is one short `docker run --rm` of the runner's own image, `--network none`, the volume at
`/node-git`: a temp file, `chmod 0644`, a rename, the volume's root `0755` — the lease's user (never
root) reads the file and cannot write it. A failed write is a WARN and is tried again at the next
look. Running leases gain the mount at their next recreate: the volume is not in the mounts label,
so the release that brings it stops no lease.

**The artifacts routing** (qits-3004). Beside `gitconfig` the runner keeps `artifacts.env`, written
by the same writer the same way (only on change, `0644`, root's). While artifacts is on, the mirror
is `healthy` and a probe from the lease network reached `/ready/artifacts`, it holds

    QITS_NODE_MAVEN_REPOSITORY_URL=http://<gateway>:47380/artifacts/registry/artifacts/maven/maven
    QITS_NODE_MAVEN_CENTRAL_URL=http://<gateway>:47380/artifacts/mirror/mirror/maven/central
    QITS_NODE_MAVEN_GOOGLE_URL=http://<gateway>:47380/artifacts/mirror/mirror/maven/google
    QITS_NODE_NPM_REGISTRY_URL=http://<gateway>:47380/artifacts/registry/artifacts/npm/npm/
    QITS_NODE_NPM_PROXY_URL=http://<gateway>:47380/artifacts/mirror/npm/npmjs/
    QITS_NODE_GOPROXY=http://<gateway>:47380/artifacts/registry/artifacts/go/go,http://<gateway>:47380/artifacts/mirror/mirror/go/golang,off

which the workspace profile, npm shim and jdtls wrapper read on every invocation; otherwise it is
empty, and they keep the platform URLs. The workspace image does not read `QITS_NODE_GOPROXY` yet:
it sets no platform `GOPROXY` at all. **RELEASE leases** (qits-3377) mount neither file: while `artifacts.env` is written, a RELEASE
lease **created** then gets the node's values in place of its spec's `QITS_MAVEN_REPOSITORY_URL`,
`QITS_MAVEN_CENTRAL_URL`, `QITS_MAVEN_GOOGLE_URL`, `QITS_NPM_REGISTRY_URL`, `QITS_NPM_PROXY_URL` and `GOPROXY` (only those
the spec sets; never part of the spec-hash or mounts label). With `GOPROXY` the lease also gets
`QITS_NODE_GOPROXY`, the same value (qits-3308): the Go origin check accepts a plain `http` entry
only when it is one of that variable's, so only the runner sets it and a spec's own is dropped. A
Go image build gets the node's `GOPROXY` through its build arg. Go falls through to the next entry
only on 404 or 410, so, as for Maven and npm, a mirror that fails mid-run fails that run's misses;
`off` stays last. A running lease keeps the URLs it was created with. Publishing never reads these
variables. A RELEASE lease runs on the lease network, never on `bridge` or the build network.

**A release command never reads from the platform while the node mirror is on** (qits-3986, owner
rule: release nodes always use the local proxy). Each command a RELEASE lease or the preparer
starts gets the mirror's addresses of that moment (`LeaseExecs.envOf`). While the `Ack` turns a
part on (artifacts, git, images) that is not routed yet — right after a runner start, a mirror
replacement or an unhealthy look — the runner refuses the command for now (`EXEC_REFUSED`, naming
the node mirror, `NodeMirrorPlane.releaseWaits`), and qits-release runs it again later. Only with
the mirror off, or refused, does a command get the platform's URLs. A lease with its own image
builder gets the shared builder's registry tables of that moment in each command too, not those of
its create. Before the git routing names the mirror, the runner makes the git state volume's root
`0755` (the mirror image's data directory is `0750` for its own uid, and a new volume copies that),
once per mirror container, so the preparer can read `/qits-node-git`.

With both options on, the container's health is both parts' readiness: a part that is not ready
makes the container `unhealthy` and withdraws both routings until it is.

**The image part** (qits-3005) routes no lease: lease images keep going through dockerd, which
already keeps them on the node. Its only client is the builder, whose toml lists it first (see "The
build plane"); an images-only mirror leaves `gitconfig` and `artifacts.env` empty.

The known limits:

- **The driver has no read-only mount.** qits-containers-driver's `ContainerSpec` cannot say `:ro`,
  so the volume is mounted read-write and the file's ownership is what keeps a lease from writing it.

Health: `nodeMirror` is always ok and reports only: `data: {option, container, state, health, stamp,
configuredStamp, gateway, routing, artifacts, images, resets}`, `resets` the generations applied
(`{"git": <n>, "artifacts": <m>, "images": <k>}`), `artifacts` `{on, ready, routed}`
(qits-3004: the option, `/ready/artifacts` reached from the lease network for the running build,
`artifacts.env` names the mirror), `images` `{on,
ready, buildGateway, volume, builder}` (qits-3005: the option, the mirror healthy under the build
that binds the build gateway, that gateway, the image cache volume, the builder's toml lists the
cache), `option` the git option,
`state` one of `absent`, `starting`, `healthy`, `unhealthy`,
`routing` what the file was last written as (`mirror`, `githost`, `unwritten`), or `unreachable`
while the mirror is healthy and the last probe from the lease network failed.

### Environment

| Variable | Meaning | Default |
|---|---|---|
| `QITS_SYSTEM_RUNNER_URL` | qits-system's public url, `https://system.qits.<domain>`. | required |
| `QITS_SYSTEM_RUNNER_ID` | The target id the targets page minted. | required |
| `QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN` | One-time registration token, needed until registered. | required until registered |
| `QITS_SYSTEM_RUNNER_SLOTS` | How many leases this machine runs, reported to the server. **The server decides the target's actual total from its memory and an operator's setting, and sends it back in every `Ack`; this is only the reported figure.** | `1` |
| `QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME` | An existing docker volume every WORKSPACE and DESK lease (and the login probe) mounts at `/claude-home`; `-` for the runner's own. Recorded in `node-volumes.json`. | unset: the recorded one, else `qits-system-runner-dot-claude-<id8>` |
| `QITS_SYSTEM_RUNNER_M2_VOLUME` | Likewise for `/caches/m2`. | unset: the recorded one, else the runner's own |
| `QITS_SYSTEM_RUNNER_PNPM_VOLUME` | Likewise for `/caches/pnpm`. | unset: the recorded one, else the runner's own |
| `QITS_SYSTEM_RUNNER_STATE_DIR` | Where `client.json` and `node-volumes.json` live — the state volume's mount point. | `/var/lib/qits-system-runner` |
| `QITS_SYSTEM_RUNNER_DOCKER_BINARY` | The docker CLI. | `docker` |
| `QITS_SYSTEM_RUNNER_DOCKER_TIMEOUT` | Seconds any one docker call may take. | `120` |
| `QITS_SYSTEM_RUNNER_ROLLOVER_TIMEOUT` | Seconds a successor has to take over. | `180` |
| `QITS_SYSTEM_RUNNER_SELF_UPDATE` | `false`: ignore updates (deployer-managed; the `Hello` then announces `pullsBeforeDrain: false`). | `true` |
| `QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER` | `false`: keep the Claude login on the credential volume rather than handing it to qits-egress (see "The Claude login lives in qits-egress"). | `true` |
| `QITS_SYSTEM_RUNNER_TELEMETRY_URL` | Where the runner's own log is shipped (OTLP). Empty switches it off. | derived |
| `QITS_SYSTEM_RUNNER_PRINT_VERSION` | `1`: print the version and exit 0, needing nothing else. | unset |
| `QITS_SYSTEM_RUNNER_DECOMMISSION` | The decommission helper's mode (the toolkit's). | unset |

| `QITS_SYSTEM_RUNNER_BUILDKIT_IMAGE` | The builder's image. | `moby/buildkit:v0.33.0` |
| `QITS_SYSTEM_RUNNER_BUILDKIT_MAX_PARALLELISM` | Build operations the builder runs at once. | the target's slot total: the server's, once an `Ack` has named it, else `QITS_SYSTEM_RUNNER_SLOTS` |
| `QITS_SYSTEM_RUNNER_BUILDER_CONCURRENT_BUILDS` | A cap on how many image builds the shared builder runs at once, and on its memory at 8 GiB each; it only ever lowers what the node's release memory gives (qits-3957). | unset: the node's release memory decides, one build where it offers none |
| `QITS_SYSTEM_RUNNER_BUILDKIT_HTTP_REGISTRIES` | Comma list of `host[:port]` the builder speaks plain HTTP to. | none |
| `QITS_SYSTEM_RUNNER_BUILDKIT_REGISTRY_MIRRORS` | Comma list of `from=to` (`to` may carry a path); the `Ack`'s `registryMirrors` win per host. | none |
| `QITS_SYSTEM_RUNNER_HOST_CGROUP` | The node's cgroup v2 tree, bound read-only into the runner's container; the memory facts in the `inventory` are read from it. Not there: every cgroup-derived fact is null. | `/qits/host-cgroup` |
| `QITS_SYSTEM_RUNNER_VMSTAT` | The kernel's counters, for the host-wide `oom_kill`. | `/proc/vmstat` |
| `QITS_SYSTEM_RUNNER_PULL_RESERVE` | The free disk a warm pull or a pre-pull must leave (qits-4266): a byte figure, a share of the disk or both, the larger winning — `20GiB,15%`, `30GiB`, `10%`; `0` switches the guard off. Unreadable: the default, with one WARN, never a refusal to start. | `20GiB,15%` |
| `QITS_SYSTEM_RUNNER_GC_BUSY_IMAGE_SIZE` | The size above which `GC_IMAGES` keeps an image `BUSY` while an image build lease runs (qits-4367): bytes, or with a unit (`1GB`, `512MiB`; decimal as docker prints sizes). `0` holds back every image while a build runs. Unreadable: the default, with one WARN. | `1GB` |
| `QITS_SYSTEM_RUNNER_GC_REMOVAL_PAUSE` | The pause between two image removals of one `GC_IMAGES` run (qits-4367): ISO-8601 (`PT10S`) or whole seconds. Unreadable: the default, with one WARN. | `PT10S` |
| `QITS_SYSTEM_RUNNER_DISK_USAGE_BACKOFF` | How long `DISK_USAGE` answers `FAILED` without asking docker after a `docker system df` that timed out (qits-4367): ISO-8601 or whole seconds; `PT0S` switches it off. Unreadable: the default, with one WARN. | `PT1H` |
| `QITS_SYSTEM_RUNNER_KMSG` | The kernel log the OOM-kill and fault lines are read from (see "Docker events and kernel lines"). Empty switches the reader off; a device that is not there is one INFO line, never a refusal to start. | `/dev/kmsg` |

### Exit codes

The toolkit's: 0 retired or decommissioned; **2 a variable is missing or unparseable — also the
binary run with no environment**; 3 registration unreachable or 5xx; 4 a protocol version this
runner does not speak; 5 registration refused (4xx); 6 the state directory or `client.json` is
unusable. `qits-system-runner health` is the container healthcheck.

## The conversation

The lifecycle frames are qits-runner-protocol's, byte-identical to every runner's; the target
frames are this repository's (`SystemRunnerCodec`).

    runner → hello{runnerVersion, capabilityVersion, slots, capabilities{docker, arch, os, labels,
             slots, engineId, hostname, credentialVolume, buildkit, releaseIsolation, kvm,
             pullsBeforeDrain}, heldLeases}
    ack{capabilityVersion, slots, slotImages{workspace, desk, release?}, probeImage, registryMirrors,
        nodeMirror?{git, artifacts?, images?, image?, clientId?, clientSecret?, tokenUrl?, githostUrl?,
                    eventsUrl?, projectsUrl?, registryUrl?, mirrorUrl?, imageMirrorUrl?,
                    goModulePrefix?},
        nodeMirrorResets?{git, artifacts?, images?}, builderMemory?,
        adoptedLeases}
    estate{leases:[{leaseId, slotType, desired, spec, specHash, workVolume, adopt{container, volume}}], purges:[name],
           warmImages:[image], workVolumes:[workKey]}
    runner → inventory{leases:[{leaseId, state, specHash, exitCode, detail,
                       oomKills?, oomEvents?, memoryPeakBytes?, oomKilled?}], volumes:[name],
                       node?{nodeOomKills?, kernelOomKills?, memoryMaxBytes?, memoryTotalBytes?,
                             builderMemoryBytes?, builderConcurrentBuilds?, memoryAvailableBytes?,
                             swapTotalBytes?, swapFreeBytes?, memoryPressureFullAvg300?,
                             cpuCount?, cpuLoad1?, cpuPressureSomeAvg10?, ioPressureFullAvg60?}}
    probeLogin → loginState{claude, kimi, checkedAt, volume}                (PRESENT|ABSENT|UNKNOWN)
    healthCheck{requestId} → healthChecked{ok, detail, requestId, checks:[{name, ok, detail, data}]}
    signIn{signInId, harness} → signInProgress{signInId, harness, state, url, userCode, detail} …
    signInCode{signInId, code}   signInCancel{signInId}          (loginState after SUCCEEDED)
    docker{requestId, op, name, tail, since, argv, timeoutSeconds} → docker-result{requestId, status, body,
           truncated, exitCode, stderr}
    exec{requestId, op, leaseId, execId, argv, env{}, workdir, offset} → exec-result{requestId, status,
           detail, text, offset, more, execs:[{execId, state, exitCode, oomKilled, detail}]}
    upgrade{…} … runner → upgradeReady{version} … retire{…} … quarantined{…} … reinstated{…}

`slotType` is `WORKSPACE|DESK|RELEASE|IMAGE_BUILD` (a `CI` lease from a host before
qits-4010 or an `AGENT` lease from a host before qits-4213 is dropped), `desired` `RUNNING|ENDED`, `state`
`STARTING|RUNNING|EXITED|FAILED|ENDED`, a sign-in's `state`
`STARTING|AWAITING_CODE|AWAITING_BROWSER|SUCCEEDED|FAILED|EXPIRED|CANCELLED`. `spec` is `{image, env{}, user, limits{memory, memorySwap,
pidsLimit, cpus, oomScoreAdj}}`; `workVolume` is the lease's **work key** (`ws-<rowId>`,
`desk-<deskId>`, `rel-<request>`, null for a type without one), from which the runner derives the volume's name. `warmImages` is a
list of full image references (`registry…/qits/workspace:<version>`, or `…@sha256:<digest>`) to keep
pulled; absent or null is empty, which is what a server before it sends, so it is not a capability
bump — both codecs ignore a field they do not know. The `?` fields of an `inventory` (qits-1818) are
the same kind of addition: written only when not null, so an inventory without them is the document
it always was, and absent reads as null. So is the `Ack`'s `nodeMirror` (qits-3003, no capability
bump): `{"git": false}` when off, every key when on, and absent from a server before it, which the
runner reads as off. qits-system builds it with `new SystemRunnerAck(slotImages, probeImage,
registryMirrors, NodeMirror.on(image, clientId, clientSecret, tokenUrl, githostUrl, eventsUrl,
projectsUrl))` or `NodeMirror.OFF`; `NodeMirror.toString()` never prints the secret. The `Ack`'s
`builderMemory` (qits-3957) is the builder's budget in MB, the target's release memory, left out
while it offers none; absent reads as the runner's own builder, and qits-system adds it as the sixth
argument of `new SystemRunnerAck(…)`. `nodeMirrorResets` (qits-3021) is additive the same way: `{"git": <generation>}`, left out while no
reset was ever asked, absent read as none; qits-system adds it as the fifth argument, `new
NodeMirrorResets(generation)`. qits-3004 adds `artifacts`, `registryUrl` and `mirrorUrl` to
`nodeMirror` and `artifacts` to `nodeMirrorResets`, strictly additive too: each is left out while
false, null or 0, so a git-only `Ack` keeps its exact spelling and a missing `artifacts` reads as
false. The whole object is sent whenever either option is on — an artifacts-only one is `{"git":
false, "artifacts": true, …}`, which a runner before qits-3004 reads as off — and both off is still
`{"git": false}`. qits-3005 adds `images` and `imageMirrorUrl` to `nodeMirror` (sharing
`registryUrl` with artifacts) and `images` to `nodeMirrorResets`, additive the same way: an
images-only object is `{"git": false, "images": true, …}`, the git URLs possibly absent. qits-system
builds it with the thirteen-argument `new NodeMirror(git, artifacts, images, …, registryUrl,
mirrorUrl, imageMirrorUrl)` and `new NodeMirrorResets(git, artifacts, images)`. qits-3357 adds
`goModulePrefix` (`qits.<d>`, the platform's Go module prefix) to `nodeMirror`, additive the same
way: left out while null, absent read as null, ignored by a runner before it. While artifacts is on
and it is set, the runner passes it to the mirror as `QITS_MIRROR_NODE_GO_MODULE_PREFIX`; a changed
value moves the stamp and replaces the mirror like any other environment change, routing emptied
first. qits-system builds it with the fourteen-argument constructor, `goModulePrefix` last; the
thirteen-argument one stays and sends none.

The routing is emptied before a mirror is replaced, turned off or reset only while that mirror
runs (qits-3545). A mirror that is stopped serves nothing, so when the routing cannot be written
(seen on a node whose disk was full) the runner logs it and replaces or removes the stopped mirror
anyway; the new one comes up at the same address. A running mirror still waits for its routing.

qits-3372 adds, with no capability bump (a peer branches on nothing): `RELEASE` to `slotType`;
`slotImages.release`, left out while null, so an `Ack` without it is spelled as before and refuses
every RELEASE lease; the `estate`'s `workVolumes`, always written after `warmImages` and absent read
as empty; and the `docker` op `LOG_PAGE`. A runner before qits-3372 refuses an estate that names
RELEASE and a `docker` frame that asks `LOG_PAGE`, so qits-system grants RELEASE only on a target an
operator gave release memory, and an operator does that only on a runner that runs them.

qits-3601 adds, with no capability bump: a lease entry's `memory` and `role` and a lease report's
`memoryLimitBytes`, each left out while null; and the `exec`/`exec-result` frames (`op`
`START|STATES|LOG_PAGE|CANCEL`, exec `state` `RUNNING|EXITED|FAILED|CANCELLED`; an `exec` names the
request it works for as `workVolume` and, on `LOG_PAGE`, `secretEnv`). A runner before it
drops an `exec` frame unanswered and ignores the new fields: a resize is not applied, and a RELEASE
lease without a step script — the preparer too — is FAILED. So release the runner first.

A lease's memory limit goes down only when nothing in it would be killed for it (qits-4348). Before
a `docker update` to a smaller limit the runner looks into the container: a cancelled command with
live processes, or memory in use that the kernel cannot reclaim and that would leave less than 32 MiB
free below the new limit, keeps the limit as it is. (An idle release container needs about 4 MiB, so
it fits the 128 MiB floor.) The inventory then reports the larger `memoryLimitBytes` with the current
entry's `memoryLimitGeneration`, so a command that needs no more than that may start. The shrink is
tried again after 2.5 s for its first three tries, then at every look (15 s), and also after an
estate, a cancel or a command's end. A shrink that was held also waits for every running command that
started under more than the new limit (`START` notes it in the command's `limit` file), because a JVM
sizes its heap from the limit it starts under; so does the first shrink a restarted runner sees. A
larger limit is set at once.

The further tries look into the container outside the converge lock, and help a RELEASE lease that
only memory holds: pages not yet written are written first when they alone are too many (`sync -f` on
the work directory), and with no command running, what ended commands left behind is ended (TERM, 2 s,
KILL). `START` exports `QITS_EXEC_DIR=/tmp/qits-exec.<exec id>` into each command's environment, and
only a process whose marker names an ended command of that container is ever signalled. One that holds
no shrink back is left alone, as a later step may use it; one a runner before this started has no
marker and is left alone too. Each docker call of a look has 8 s; one that times out leaves the lease
alone for 30 s, doubled each time up to 5 min.

The log says `keeps lease <id>'s memory at … does not set …` when a shrink is held, as a WARN at the
seventh try held by anything but a running command, or after 10 minutes whatever holds it, `ended <n>
process(es) that exec <id> left behind in lease <id>`, and `set lease <id>'s memory to …` when it is
applied. `CANCEL` ends a command's descendants and marked processes outside its process group too, and
answers once they are gone, or warns that some outlived the kill: 10 s after TERM and 2 s after KILL,
as qits-system waits 15 s.

qits-3677 adds, with no capability bump: the `docker` op `DISK_USAGE` — `docker system df`, the
node's four totals answered as `{"types": [{Type, TotalCount, Active, Size, Reclaimable}…]}`, no
name in it, under a deadline of its own (120 s: docker sizes every volume to say it, qits-1621) —
and the node mirror in the `docker` frame's view: `LIST_CONTAINERS` and `LIST_VOLUMES` add the
mirror's container and its state, artifacts and image volumes as rows with `ownedBy: mirror`
(the owner-labelled rows now carry `ownedBy: label` in the container listing too), and
`INSPECT_CONTAINER`, `LOGS`, `LOG_PAGE` and `INSPECT_VOLUME` admit them. `EXEC`, `STOP` and
`REMOVE` of the mirror are `REFUSED`, as for the runner's own container: the plane owns its
lifecycle and a reset replaces it. One counts as the mirror when its name is exactly one the
runner derives for it **and** it carries the mirror's stamp label `qits.system.runner.mirror`,
which every mirror container and volume has carried since qits-3003 — so a mirror made before
this change is seen as it is, with nothing relabelled. It still never carries the owner label,
which the reconcile removes containers by (`EstateReconcileTest` holds it). A runner
before qits-3677 refuses a `docker` frame that asks `DISK_USAGE`.

qits-3677 also adds, with no capability bump, the `docker` op `VOLUME_SIZES`: `docker system df
-v`, read with qits-containers-driver's reader (`DockerContainersDriver.readVolumeUsage`), answered
as `{"volumes": [{name, ownedBy, sizeBytes, links}…]}` for exactly the volumes `LIST_VOLUMES`
answers, in its order — every other volume on the node is dropped. `sizeBytes` and `links` are null
where docker did not measure them (never 0), and for an owned volume `df -v` did not name. Under
120 s of its own (`ContainersTimeouts.VOLUME_USAGE`); a `df -v` that failed, timed out or passed the
runner's stdout cap is `FAILED`, never a short list. `LIST_VOLUMES` itself is unchanged and never
sizes anything. A runner before it refuses a `docker` frame that asks `VOLUME_SIZES`.

qits-4261 adds, with no capability bump: the `docker` ops `GC_IMAGES`, `GC_VOLUMES` and
`GC_BUILD_CACHE` (unnamed), whose request is the `docker` frame's new last key `gc` — a JSON object
as a string, left out while null — and the `estate`'s new last key `hostCleanup` (`OWN` | `NODE`),
left out while null. See "Host cleanup: the only node-wide removals". A runner before it refuses a
`docker` frame with an op it does not know (qits-system answers 409: the runner is too old for host
cleanup) and ignores `hostCleanup`.

qits-4367 adds, with no capability bump: the image keep reasons `BUSY` and `NOT_ATTEMPTED` and the
image report's `stopped` (a string, null when the run went through). Reasons were always free
strings in the report, which qits-system relays verbatim.

qits-3545 adds, with no capability bump: a lease entry's `repository` (`{projectId, name}`), left out
while null and read as none when this version cannot read it (an estate never fails on it). A runner
before it ignores the field, and the lease runs without the mirror's objects. So release the runner
first, then pin qits-system to its protocol.

qits-4786 adds, with no capability bump: the Hello capability `pullsBeforeDrain` (always written,
absent reads as false) and the lifecycle frame `upgradeReady{version}` (qits-runner-protocol's). A
self-updating runner announces `pullsBeforeDrain: true`: it pulls an `Upgrade`'s image while it
still serves, drains only once the pull succeeded and says so with `upgradeReady`, and qits-system
keeps such a runner serving until then. A deployer-managed one (`QITS_SYSTEM_RUNNER_SELF_UPDATE=false`)
announces false. A host before it drops `upgradeReady` as an unknown type and stays connected.

## Layout

- `system-runner-protocol/` — published as `eu.wohlben.qits:qits-system-runner-protocol`: the
  frames, `SystemRunnerCodec`, the Hello and Ack extensions (`SystemRunnerCapabilities`,
  `SystemRunnerAck`), the identity roots and `SystemRunnerBinary.VERSION` — the image tag. Depends
  on `qits-runner-protocol` only.
- `system-runner/` — the binary: `Main`, `SystemRunnerIdentity`, `SystemRunnerDomain`,
  `SlotPolicy`, `LeaseLauncher`, `LeaseContainers`, `TargetVolumes`, `LegacyAdoption`,
  `LoginProbe`, `BuildPlane`, `BuildkitSettings`, `NodeMirrorPlane`, `TargetHealthChecks`,
  `ContainerEvents`, `KernelLog`, on
  `qits-runner-toolkit`.
- `docker/` — `Dockerfile`: the musl toolchain (its `tarballs` and `toolchain` stages, qits-3883),
  the native musl compile and the image.
- `pacts/` — the toolkit's REST calls as this daemon's consumer pacts.
- `.config/qits/release.yml` — the gate (the suite, the native binary's smoke) and the release (the
  image, then the jar).

## Releasing

A release request gates on `./mvnw verify` and a smoke test of the built native binary, run in the
step itself (no docker socket): it prints this tree's version with
`QITS_SYSTEM_RUNNER_PRINT_VERSION=1` and exits 2 with no environment. The release pushes the image
first and publishes the protocol jar after it. See `AGENTS.md` for the working rules.

Release path verified 2026-12-16 (qits-3993).
