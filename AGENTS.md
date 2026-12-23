# qits-system-runner-daemon — working notes

Read `README.md` first: it is the operator's view of what the runner does on a node. This file is
the working conventions on top of it. It deliberately mirrors qits-projects-desk-runner-daemon's
`AGENTS.md`, the template this repository was copied from; where it differs, it says why.

## The rules that shape everything

**The runner is qits-runner-javalib's, embedded.** Registration, the bearer, the control socket,
the slot ledger, self-update, decommission, the heartbeat, housekeeping, the runner's own log
shipping and the install-script template are `eu.wohlben.qits:qits-runner-toolkit`. This repository
supplies exactly what the toolkit asks an embedder for: a `RunnerIdentity` (`SystemRunnerIdentity`,
whose roots are `KnownRunnerNamespaces.SYSTEM`), a sealed frame set with its `DomainCodec` (the
protocol module), a `RunnerDomain` (`SystemRunnerDomain`) and a `main` (`Main`). **Never fork or copy
a toolkit class.** A case the toolkit's public API cannot express is a gap fixed there, released,
and pinned here.

**The server allocates.** The `estate` is the whole desired state; there is no `reserve`, `take`
or `backlog`. The slot ledger only counts running leases, so `heldLeases` says what a reconnecting
runner still runs.

**A clone of this repo alone builds and tests green** — given the platform's maven repository.
No docker, no prior `mvn install` elsewhere, no credentials. `./mvnw verify` is the gate.

**It compiles to a fully static musl GraalVM native image** (the `toolchain` stage of
`docker/Dockerfile`). No Jackson, no REST client, no docker SDK; every docker call goes through the
toolkit's process seam (`RunnerDocker`, `qits-containers-driver`), under a deadline. **Every docker argv is a
`qits-containers-driver` builder** (`DockerArgv`, `SwarmArgv`, `HostRunArgv`, `ExecArgv`;
qits-2289): the binary is only ever a builder's first argument, never the head of a hand-built
list. A spelling the library lacks is added there and released, never spelled here. The one fork
of its own is the sign-in's (`SignInProcesses`), whose argv is still `HostRunArgv`'s.

**A healthy runner never exits**, and **a rollover never drains**: `quiescent()` is "no convergence
in flight", never "holds nothing". Lease containers are node state that outlives the process.

**A self-updating runner pulls before it drains** (qits-4786): `SystemRunnerDomain.pullsBeforeDrain()`
is `QITS_SYSTEM_RUNNER_SELF_UPDATE`, the `Hello` capability `pullsBeforeDrain` says the same, and
`onUpgradeReady` sends `UpgradeReady(version)` once the toolkit's pull succeeded, just before it
drains. A deployer-managed runner keeps the toolkit's default (drain first) and announces false.

**Nothing is removed before an `estate` has arrived on the current connection**, an absent list
is malformed, never "holds nothing", and **a work volume goes only on an `estate.purges` entry**.
`estate.workVolumes` only ever makes a volume (qits-3372), never removes one.

## The slot policy is the boundary

`SlotPolicy` is the table in the README, one enum value per slot type, and `SlotPolicyTest`
asserts every cell. A `LeaseSpec` can say an image, an environment, a user and limits — never a
mount, a network, a capability, `--init` or a restart. A change to what a slot type may do is a
change to that table, reviewed as one, with the test cell beside it.

- **An image build never mounts the credential volume or the agent caches**, and WORKSPACE and
  DESK never get `BUILDKIT_HOST`; `SlotPolicyTest` holds both. An image build's build
  network is a `docker network connect` of the runner's own (`BuildPlane.connect`); a failed
  connect removes the container again. The CI (qits-4010) and AGENT (qits-4213) slot types are
  removed: the codec drops an `estate` lease of either, and the `Ack`'s `slotImages.ci` and
  `slotImages.agent` are ignored.
- **No lease process starts before its networks are joined** (qits-2270): `docker create`, then
  each `docker network connect` (`qits-private`, then the build network), then `docker start`
  (`LeaseLauncher.launch`). Never the driver's `run`, which starts the container before it joins
  `extraNetworks`. `EstateReconcileTest` pins the order.
- **Every lease runs on the runner's lease network** (`LeaseNetwork`,
  qits-2269): `qits-system-runner-leases-<id8>`, owner-labelled, `enable_icc=false`, made by the
  runner's own `docker network create` when a look says it is absent, before every
  `docker create`, whose `--network` it is — so the lease has docker's embedded `127.0.0.11` from
  the create on. One that cannot be made fails the lease — never a fallback to `bridge`, where
  docker writes the `--dns` servers into resolv.conf and musl asks them all at once. It is the
  create's network (`SlotPolicy.runNetwork`), a teardown item after every container, and a
  lease found off it is reported `resolversStale`.
- **On the platform host every lease joins `qits-private` with qits-dns's VIP as first resolver**
  (`PlatformDns`, qits-2062, qits-3261): the one swarm service labelled
  `qits.platform.deployments.app-name=qits-dns`, its VIP on the overlay, then the runner's own
  upstreams less loopback and less `qits-private`'s subnets (a former VIP lingers in docker's
  `# ExtServers:` line). The list qits-deployments hands every private service; no edge is in it.
  When the node has the overlay and the list cannot be made, the lease FAILS with the reason and
  one ERROR line — never a fallback to the node's resolvers, the tunnel's or an edge's. Applied to
  the policy's spec just before the create and never part of the spec-hash or mounts label; a
  lease whose first resolver is not qits-dns's VIP is reported `resolversStale`, and its owner
  refreshes it. Read-only, never throws; off the platform host it adds nothing and `NodeTunnel`
  decides. The create argv is the driver's (`DockerArgv.create`, its run argv as a `docker
  create`), so `--dns` is the driver's; the runner does the join (`ContainerSpec.extraNetworks`)
  before the start.
- **Host-published UDP ports get their stale conntrack entries cleared** (`UdpConntrackSweep`,
  qits-3554): on each container start (and a sweep of running ones at first subscribe and after a
  failed stream), one privileged host-network helper per slot from the runner's own image runs
  `conntrack -D -p udp --orig-port-src <port> -s <docker_gwbridge subnet>` for each port, now, at
  10 s and at 60 s. Capped at 16 ports per container, deduped per (port, subnet, slot), 32 slots
  queued at most, one sweep per container id per 10 s. No name or port is special-cased; port and
  subnet are validated and passed as separate argv elements after a fixed script.
- **The build plane is the target's own** (`BuildPlane`): every name derived, none configurable,
  never `qits-buildkitd` / `qits-buildkitd-state` (`BuildPlaneNamesTest`). The builder carries the
  stamp label, never the owner label — `SystemRunnerDomain.removeOutside` removes every
  owner-labelled container that is not a listed lease (one of no lease after 10 minutes, qits-4383). It is the one privileged `docker run`, a fixed argv through
  `RunnerDocker`, and its three names are the domain's `TeardownItem`s.
- **The builder runs under a derived memory cap** (qits-2503, qits-3957): `--memory`
  `BuildPlane.memoryCapBytes()` = the node's release memory, the `Ack`'s `builderMemory` MB
  (`BuildkitSettings.budget`), else `…_BUILDER_CONCURRENT_BUILDS` (or 1) × 8 GiB
  (`MEMORY_PER_BUILD`), no `--memory-swap`, no setting of its own. The release memory is one budget
  qits-system charges each image build from, so the builder may take all of it; the operator's
  setting only lowers it. Never a fixed per-node width. The cap is in the
  stamp, so a changed width replaces the builder (never under a running build, qits-2260), and the
  inventory reports it as `node.builderMemoryBytes` (`NodeMemory`'s fifth, nullable component) —
  the builds a lease sends there run in the builder's cgroup, outside every lease's cap. The builder's
  width itself travels as `node.builderConcurrentBuilds` (the sixth, qits-2568), which placement
  caps the image builds by (width + 1). A **raised**
  cap does not wait for that replacement: a stale builder kept under image builds whose
  `HostConfig.Memory` is below the cap gets it in place (`docker update --memory --memory-swap`,
  `BuildPlane.raiseInPlace` through `DockerArgv.updateMemory`, qits-2565; swap keeps docker's
  ratio); a lower cap, or `0` (unlimited), is never applied in place. The stamp label stays stale, so the builder is still replaced at the next gap.
- **The builder's width is as many 8 GiB builds as its cap holds**, at least one, capped by
  `…_BUILDER_CONCURRENT_BUILDS` (`BuildPlane.concurrentBuilds`, qits-3957).
- **The builder pulls through the node's image cache first** (qits-3005): while the `Ack`'s
  `nodeMirror.images` is on and `NodeMirrorPlane` has read the build network's gateway, the domain
  hands the plane a `BuildPlane.NodeCache` (`withNodeCache`, under the domain's plan lock, after the
  `Ack`'s merge — never a merge over a merge) and the toml lists `<gw>:47381/r|/m|/m/<slug>` before
  each current mirror, plus `<gw>:47381` as an http registry. Hosts come from the `Ack`'s URLs, never
  a hardcoded domain; not health-gated (BuildKit falls through); no forced builder restart — the
  stamp moves and the idle-only replacement applies. Images off renders today's toml byte for byte
  (`BuildPlaneTest`). The image cache has its own volume and reset; a git or artifacts reset never
  touches it, nor an images reset theirs (`NodeMirrorPlaneTest`).
- **A RELEASE lease runs one step and exits** (qits-3372): its work volume `rel-<request>` alone at
  `/workspace`, the lease network, cap-drop ALL and no-new-privileges, `--init`, no restart, no
  build plane, no cache, no credential volume. Its command is the policy's `STEP_WRAPPER`, which
  runs the spec's `QITS_RELEASE_STEP` with stderr joined to stdout. The exit code is the step's;
  the owner reads the log with `LOG_PAGE` and then ends the lease.
- **A RELEASE lease without a step script is held open** (qits-3601): `HOLD_WRAPPER`, and the owner
  runs each step in it with the `exec` frame (`LeaseExecs`). The commands' files live in the
  container's `/tmp/qits-exec.<execId>/`. Their environment comes on stdin, never in an argv or a
  file, and is kept in memory only to redact the log; a log whose secrets are gone (a runner
  restart) is withheld, never served raw. Every command runs as the container's user: repository
  code is trusted (owner ruling 2026-12-09), so there is no wall between requests. The scripts are
  tested for real (`LeaseExecsTest`), and by hand on busybox and bash: busybox needs `setsid`, its
  `set -m` does nothing without a terminal. Never add an option that puts a value on a command
  line.
- **Release isolation** (qits-3510, capability `releaseIsolation`): a RELEASE request spec's
  `mountPolicy: GIT_READ_ONLY` mounts `<release work>/<work key>/git` read-only over the work
  volume at `/workspace/git` and `/work/<work key>/git`, through a second bound volume
  (`ReleaseWork.ensureGit`); refused on the preparer and every other type. An exec's `secretFiles`
  turns each secret variable into a 0400 file in `/dev/shm/qits-exec.<execId>/` and `<KEY>_FILE`,
  exit 73 when `/dev/shm` is no tmpfs. Both are closed: an unknown policy or a non-boolean flag is
  a malformed frame, never ignored.
- **A release request lease may build its own images** (qits-3959, `SlotPolicy.imageBuilder`): spec
  env `QITS_RELEASE_IMAGE_BUILDER=rootless-buildkit` on a RELEASE request lease with a numeric uid
  that is not 0 — refused on the preparer, on every other type, for any other value or a named user.
  The container runs as `uid:uid`, without no-new-privileges, and gets the driver's
  `UserNamespaces` beside the spec: `--cap-add` SETGID and SETUID after the drop and docker's
  default seccomp profile plus what runc needs in a user namespace (`UserNamespaceProfile` writes
  it to the state directory, where the docker CLI reads it). On a host with AppArmor on (or
  unreadable) it also runs `apparmor=unconfined`, as docker-default denies runc's mounts: the release
  pipeline is the owner's trusted pipeline (owner ruling 2026-12-09). Rootless BuildKit in the image then
  builds the request's images under the lease's own memory. Such a lease also gets
  `QITS_RELEASE_BUILDKIT_REGISTRY_CONFIG`: base64 of `BuildPlane.registryToml()`, the
  `[registry."<host>"]` tables of the shared builder's toml as the current plane renders them (the
  node cache first while it serves, the `Ack`'s and the environment's mirrors, the http registries)
  and nothing else, so its buildkitd pulls as a shared build does. Decided at the create, never
  hashed; a spec's own is dropped. The cache's `<build gateway>:47381` is a host address, so the lease
  network reaches it as it reaches the lease gateway's 47380.
- **An image build that names a repository builds from git** (qits-3952, `SlotPolicy.IMAGE_BUILD_GIT`):
  no work volume. Its wrapper fetches the one commit `QITS_IMAGE_BUILD_GIT_SHA` of
  `QITS_IMAGE_BUILD_GIT_URL` with `QITS_IMAGE_BUILD_GIT_TOKEN` into the container's `/tmp`, drops
  `.git`, unsets the token and runs the same `buildctl` there. One that names a worktree still builds
  from its work volume.
- **An entry's `memory` is applied in place** (qits-3601): `docker update --memory --memory-swap
  2×`, never a recreate; the inventory reports `memoryLimitBytes` from `HostConfig.Memory`.
- **The preparer** (qits-3601): a RELEASE entry with `role: PREPARER` runs under `SlotPolicy.PREPARER`
  — the target's release work volume whole at `/work`, restart unless-stopped. While the estate has
  one, each `rel-` work volume is made bound to its directory in that volume (`ReleaseWork`), so the
  preparer sees every request and a request's lease only its own. A request's lease mounts its
  volume at `/workspace` and at `/work/<work key>`, the preparer's path for it, which is also a
  command's default workdir there: git worktree links are absolute paths.
- **RELEASE reads artifacts through the node mirror** (qits-3377): one cell,
  `SlotPolicy.NodeArtifacts`, says which types put the node's artifacts values (and
  `QITS_NODE_GOPROXY`) in the lease's environment and from which networks they must be reached —
  `LEASE_NETWORK` (`NodeMirrorPlane.leaseArtifacts`) for RELEASE, `SPEC` for the agent types, which read
  `artifacts.env`. Never branch on the slot type for this; change the cell. `LEASE_NETWORK` also
  carries `QITS_NODE_GIT_URL` while the git routing is written (`NodeMirrorPlane.leaseGit`), so the
  release checkout fetches from the node mirror first. A RELEASE command never starts with the platform's URLs while
  the `Ack` turns a mirror part on that is not routed yet (qits-3986, `NodeMirrorPlane.releaseWaits`):
  it is refused for now, naming the mirror; an own-builder lease's commands get the builder's
  registry tables of the moment. The git state volume's root is made `0755` before git is routed. `SlotPolicyGoldenTest` holds the create argv
  of WORKSPACE and DESK byte for byte, and RELEASE's in a file of its own.
- **A release container borrows the node git mirror's objects, read-only** (qits-3545,
  `NodeGitObjectsView`, `SlotPolicy.nodeGitObjects`): a RELEASE entry's `repository` gets
  `<projectId>/<name>.git/objects` of the mirror's state volume by `volume-subpath` at
  `/qits-node-git/<projectId>/<name>.git/objects` (`QITS_NODE_GIT_OBJECTS`), only with git on,
  docker 26+ and the repository in the mirror; the preparer gets the whole volume at
  `/qits-node-git` (`QITS_NODE_GIT_MIRROR`). Views go beside the spec to `DockerArgv.create`, never
  into the spec hash or mounts label. Nothing ever writes to the mirror. A git reset waits while any
  other container mounts the state volume (`NodeMirrorPlane.heldBy`). Neither container is made
  while git is on but not routed yet (qits-4030, `NodeGitObjectsView.waits`,
  `NodeMirrorPlane.gitWaits`): the lease is `STARTING`, and the routing converges the estate again.
- **The user is the spec's and never root** (`0`, `root`, with or without a group).
- **The image must start with `Ack.slotImages.<type>`**; RELEASE's prefix is a directory, so the
  next character must be `/`, `:` or `@`.
- **Policy-owned env keys** (`BUILDKIT_HOST`, `HOME`, `CLAUDE_CONFIG_DIR`) in a spec fail the lease
  with a detail naming the key. The policy sets `CLAUDE_CONFIG_DIR=/claude-home/.claude` for every
  type that mounts the credential volume; `HOME` stays the image's.
- **Legacy adoption** accepts exactly the two retired runners' patterns (`LegacyAdoption`); anything
  else is `adopt name not allowed`.

## Module conventions

`eu.wohlben.qits.systemrunner.protocol` (the published jar `qits-system-runner-protocol`) and
`eu.wohlben.qits.systemrunner` (the binary), one package per module.

**The protocol module depends on `qits-runner-protocol` and nothing else**, enforced by
`maven-enforcer-plugin`. qits-system-service (Jackson) and the native runner (Vert.x) both link it.
Plain records, plain constructors, no annotations; fields are read through `WireMaps`.

**`Main` is the only CDI bean.** Everything below it is a plain class taking its collaborators as
constructor arguments; nothing reads configuration — the toolkit's `RunnerSettings` parses the
environment (`QITS_SYSTEM_RUNNER_*`), and `Main` parses the runner's own beside it
(`ExternalVolumes`: `…_CREDENTIAL_VOLUME`, `…_M2_VOLUME`, `…_PNPM_VOLUME`, exit 2 on a bad name,
resolved against the state volume's `node-volumes.json` by `NodeVolumeRecord` so a reinstall keeps
them — unset means recorded, `-` means the runner's own;
`BuildkitSettings`: `…_BUILDKIT_IMAGE`, `…_BUILDKIT_MAX_PARALLELISM`, `…_BUILDER_CONCURRENT_BUILDS` (a cap),
`…_BUILDKIT_HTTP_REGISTRIES`, `…_BUILDKIT_REGISTRY_MIRRORS`, likewise;
`KernelLogSettings`: `…_KMSG`, qits-3206, where empty means off).
`…_BUILDKIT_MAX_PARALLELISM` defaults to the runner's own slot total. It only sets how far a
build fans out its own stages; placement, by the builder's width (`…_BUILDER_CONCURRENT_BUILDS`
caps it), bounds how many builds — native-image builds included — run at once.

**An external node volume is never the runner's.** It is never created, labelled or removed; a
missing one fails the lease before `docker run`, because `-v` would create it empty.

**Every name on a node is derived** (`TargetNames`, `TargetVolumes`, the identity), never taken
whole from a frame: a lease id and a work key pass `TargetNames.ID` before they become part of a
name. The names are spelled `<namePrefix>-<purpose>-<id>-<id8>` by hand because
`RunnerIdentity.nodeName` caps its purpose at 41 characters and `lease-<uuid>` is 42.

## Testing

Plain JUnit 5. **No Mockito, no `@QuarkusTest`.** The runner is driven through the toolkit's own
fixtures: `FakeRunnerHost` and `FakeDocker`. `EstateReconcileTest` is the lifecycle suite; start a
new case from it. Test names are sentences describing the behaviour.

## Adding a target frame or field

1. A record in `system-runner-protocol`, added to `SystemRunnerMessage`'s `permits` list.
2. `SystemRunnerProtocol.Type`/`Field` constants — never a bare string at a call site.
3. Encode and decode arms in `SystemRunnerCodec`, the round-trip list and the golden spelling in
   `SystemRunnerCodecTest`.
   A frame or a variant worth pinning goes into `GoldenFramesTest`'s catalog too: rerun it with
   `-Dgolden.update=true` and copy `src/test/resources/golden-frames/` to qits-system-golib's
   `protocol/goldenframes/frames/` — the two copies must stay identical (qits-4294).
4. Bump `SystemRunnerProtocol.CAPABILITY_VERSION` only if a peer must branch on it.
5. **Release this repository, then the maintenance bump moves the pin in qits-system-service.**

## Untrusted input

A `LeaseSpec` arrives over a socket and becomes an argv to a root-equivalent daemon:

- **The shape is the boundary**, and the slot policy is the rest of it.
- **The runner's own label namespace (`qits.system.runner.`) is the driver's.**
- **Every listing and removal selects by the runner's own label or a name it derived** (or, for
  adoption and purges, a name matching a retired runner's pattern), never host-wide and never by
  `name=`.
  The `docker` frame's view of the node mirror (qits-3677) selects by both: the mirror's stamp
  label `qits.system.runner.mirror` and the exact names `NodeMirrorPlane` derives. The mirror
  never gets the owner label: `SystemRunnerDomain.removeOutside` removes every owner-labelled
  container that is not a listed lease. `DISK_USAGE` (`docker system df`) is the one read of node-wide totals; it
  answers no name.
  `VOLUME_SIZES` (`docker system df -v`) reads node-wide too, and drops every row that is not in
  `LIST_VOLUMES`'s answer before it is answered.
- **The host cleanups are the only node-wide removals** (qits-4261, `HostCleanup`), beside the
  toolkit's dangling-image prune: `GC_IMAGES` (on demand only; on `NODE` unused, unprotected,
  unpinned images older than `minAge`, by qits-containers-driver's `ImageKeepRules`; on `OWN`
  dangling ones only), `GC_VOLUMES` (on `NODE` only: anonymous volumes no container mounts, older
  than `minAge`; a named volume never) and `GC_BUILD_CACHE` (every target: docker's builder cache and
  the runner's own buildkitd's down to a keep-storage; on `NODE` also the `buildx_buildkit_*`
  builders'). The scope is the latest `estate.hostCleanup`; anything but `NODE` is `OWN`, so a
  person's machine is never pruned node-wide. Never `-f`, never `system prune`, `image prune -a` or
  `volume prune`: each removal is one image or one volume, decided here. Housekeeping
  (`HostCleanupPass`) runs the build-cache prune and, on `NODE`, the volume prune — **never** the
  unpinned-image removal, which needs the caller's pins. A missing value is never the destructive
  one: no body is a dry run, no `minAge` a default (PT6H images, PT1H volumes), no keep-storage
  10 GiB. A change to what one of them may remove is a change to the README's table and to
  `HostCleanupTest`, reviewed as one. `GC_IMAGES` is paced (qits-4367, `HostCleanupSettings`):
  an image over `…_GC_BUSY_IMAGE_SIZE` is kept `BUSY` while an image build lease runs, removals
  go one at a time `…_GC_REMOVAL_PAUSE` apart behind a `docker version` probe whose silence stops
  the run (`NOT_ATTEMPTED`, `stopped`), and "in use" includes every container's image id. Its one
  argv spelled here, `HostCleanup.inspectImageIds` (a batched `inspect --format`), waits for the
  driver to grow the builder.
- **A spec's environment is never logged**: it carries the lease's token.

## The toolkit's calls are pacted here (qits-1163)

`ToolkitPactTest` declares the token mint (qits-idp), the log export (qits-observability) and the
register door (qits-system-service, operation `registerTarget`, application `qits-system`) through
`eu.wohlben.qits:qits-runner-toolkit-contracts`, and writes
`pacts/qits-system-runner-daemon_qits-runner-javalib_<provider>.json`. qits-system-service records
no golden masters yet, so its register rows are skipped, naming the states they need; once its
golden masters are published, pin them in the root pom, rerun with `-Dgolden.update=true`, commit
the new file and declare `qits-system-service` under `contracts.pacts` in `.config/qits/release.yml`.

## Formatting

`google-java-format`, 100 columns, two-space indent. Javadoc explains *why*.

## Building

Every maven invocation on the shared host goes through the lock:

    flock /tmp/qits-maven.lock ./mvnw -B -ntp verify
