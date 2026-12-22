package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.DomainCodec;
import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.runner.protocol.health.HealthWire;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The target frames over {@code Map<String,Object>}: the {@link DomainCodec} qits-runner-protocol's
 * {@code RunnerCodec} delegates every non-lifecycle {@code type} to. Both peers use it — the runner
 * bridging the map with a Vert.x {@code JsonObject}, qits-system with Jackson — so a field is
 * spelled in exactly one place.
 *
 * <p>Build it into a socket codec as {@code new RunnerCodec<>(SystemRunnerProtocol.VOCABULARY, new
 * SystemRunnerCodec())}.
 *
 * <p><b>Tolerant where it is safe, strict where it is not.</b> Every field is read through {@link
 * WireMaps}, so unknown fields are ignored and either box for a number is fine. A missing lease id,
 * slot type, desired state — or, on a RUNNING entry, spec, spec hash or spec image — is a refusal
 * ({@code RunnerCodec} reports it as MALFORMED and the receiver drops the frame), and so is an enum
 * value this version does not know, and a missing {@code leases} on an {@link Estate} or an {@link
 * Inventory}: those lists are desired and observed state, and an absence read as "empty" would end
 * every lease on a node. {@code purges}, {@code warmImages} and {@code workVolumes} are the
 * opposite: absent is empty, because an empty one removes, pulls and makes nothing. A login
 * presence is the one tolerant enum: unknown reads as UNKNOWN. A
 * sign-in frame without its {@code signInId} (and a {@code signIn} without its harness, a {@code
 * signInCode} without its code, a {@code signInProgress} without a known state) is refused too,
 * and so is a {@code docker} or {@code docker-result} without a uuid {@code requestId} or with an
 * {@code op} or {@code status} this version does not know.
 *
 * <p>Every frame writes {@code type} first and its fields in record order; a nullable field is
 * written as {@code null} rather than left out — except the {@code inventory}'s memory facts
 * (qits-1818: a lease report's {@code oomKills}, {@code oomEvents}, {@code memoryPeakBytes} and
 * {@code oomKilled}, the frame's {@code node} and the fields inside it), which are left out when
 * null, so an inventory without them is the same document it was before they existed. Absent reads
 * as null. The same for qits-2091's three: a lease entry's {@code generation} is left out when
 * {@code 0}, a lease report's {@code resolvers} when empty and {@code resolversStale} when false,
 * and absent reads as those defaults — so neither frame changes for a lease the fields say nothing
 * about, and a peer before them reads the frame as it always did. The node's {@code
 * memoryTotalBytes} (qits-2362) joined the same left-out-when-null group, after {@code
 * memoryMaxBytes}, its {@code builderMemoryBytes} (qits-2503) after that, its {@code
 * builderConcurrentBuilds} (qits-2568) after that, and its {@code memoryAvailableBytes}, {@code
 * swapTotalBytes}, {@code swapFreeBytes} and {@code memoryPressureFullAvg300} (qits-2844) last.
 * qits-3601 added three more of that kind: a lease entry's {@code memory} and {@code role}, and a
 * lease report's {@code memoryLimitBytes}, each left out when null. qits-3545 added a lease
 * entry's {@code repository} ({@code {projectId, name}}) after {@code role}, left out when null; one
 * this version cannot read is read as none. The {@code exec} and {@code
 * exec-result} frames are refused without a uuid {@code requestId}, an {@code op}, {@code status}
 * or exec {@code state} this version knows, or a lease; an exec's {@code execs} absent is none.
 * qits-3510 added a spec's {@code mountPolicy}, after {@code limits}, and an exec's {@code
 * secretFiles}, after {@code execIds}: each left out when null or false, absent reads as none, and
 * a value this version does not know is a refusal. qits-4172 added a spec's {@code requires}, after
 * {@code mountPolicy}, left out when empty and absent read as none. qits-3983 added a lease entry's {@code
 * memoryGeneration}, after {@code imageBuild} and left out when {@code 0}, and a lease report's
 * {@code memoryLimitGeneration}, after {@code digest} and left out when null; absent reads as
 * those.
 * {@code healthCheck} and {@code healthChecked} are {@link HealthWire}'s, every runner kind's.
 */
public final class SystemRunnerCodec implements DomainCodec<SystemRunnerMessage> {

  @Override
  public Class<SystemRunnerMessage> messageType() {
    return SystemRunnerMessage.class;
  }

  @Override
  public Set<String> types() {
    return Type.ALL;
  }

  @Override
  public Map<String, Object> encode(SystemRunnerMessage message) {
    Map<String, Object> map = new LinkedHashMap<>();
    switch (message) {
      case Estate m -> {
        map.put(Field.TYPE, Type.ESTATE);
        List<Object> leases = new ArrayList<>();
        for (LeaseEntry entry : m.leases()) {
          leases.add(entry(entry));
        }
        map.put(Field.LEASES, leases);
        map.put(Field.PURGES, new ArrayList<>(m.purges()));
        map.put(Field.WARM_IMAGES, new ArrayList<>(m.warmImages()));
        map.put(Field.WORK_VOLUMES, new ArrayList<>(m.workVolumes()));
        putPresent(map, Field.HOST_CLEANUP, m.hostCleanup());
      }
      case ProbeLogin _ -> map.put(Field.TYPE, Type.PROBE_LOGIN);
      case HealthCheck m -> map.putAll(HealthWire.encodeCheck(m.requestId()));
      case SignIn m -> {
        map.put(Field.TYPE, Type.SIGN_IN);
        map.put(Field.SIGN_IN_ID, m.signInId());
        map.put(Field.HARNESS, m.harness());
      }
      case SignInCode m -> {
        map.put(Field.TYPE, Type.SIGN_IN_CODE);
        map.put(Field.SIGN_IN_ID, m.signInId());
        map.put(Field.CODE, m.code());
      }
      case SignInCancel m -> {
        map.put(Field.TYPE, Type.SIGN_IN_CANCEL);
        map.put(Field.SIGN_IN_ID, m.signInId());
      }
      case Docker m -> {
        map.put(Field.TYPE, Type.DOCKER);
        map.put(Field.REQUEST_ID, m.requestId().toString());
        map.put(Field.OP, m.op().name());
        map.put(Field.NAME, m.name());
        map.put(Field.TAIL, m.tail());
        map.put(Field.SINCE, m.since());
        map.put(Field.ARGV, m.argv() == null ? null : new ArrayList<>(m.argv()));
        map.put(Field.TIMEOUT_SECONDS, m.timeoutSeconds());
        putPresent(map, Field.GC, m.gc());
      }
      case Exec m -> {
        map.put(Field.TYPE, Type.EXEC);
        map.put(Field.REQUEST_ID, m.requestId().toString());
        map.put(Field.OP, m.op().name());
        map.put(Field.LEASE_ID, m.leaseId());
        map.put(Field.EXEC_ID, m.execId());
        map.put(Field.ARGV, m.argv() == null ? null : new ArrayList<>(m.argv()));
        map.put(Field.ENV, new LinkedHashMap<>(m.env()));
        map.put(Field.WORKDIR, m.workdir());
        map.put(Field.OFFSET, m.offset());
        map.put(Field.WORK_VOLUME, m.workKey());
        map.put(Field.SECRET_ENV, m.secretEnv());
        map.put(Field.EXEC_IDS, m.execIds().isEmpty() ? null : new ArrayList<>(m.execIds()));
        if (m.secretFiles()) {
          // qits-3510: left out when false, so an exec without it is the frame it always was
          map.put(Field.SECRET_FILES, true);
        }
      }
      case Inventory m -> {
        map.put(Field.TYPE, Type.INVENTORY);
        List<Object> leases = new ArrayList<>();
        for (LeaseReport report : m.leases()) {
          Map<String, Object> lease = new LinkedHashMap<>();
          lease.put(Field.LEASE_ID, report.leaseId());
          lease.put(Field.STATE, report.state().name());
          lease.put(Field.SPEC_HASH, report.specHash());
          lease.put(Field.EXIT_CODE, report.exitCode());
          lease.put(Field.DETAIL, report.detail());
          putPresent(lease, Field.OOM_KILLS, report.oomKills());
          putPresent(lease, Field.OOM_EVENTS, report.oomEvents());
          putPresent(lease, Field.MEMORY_PEAK_BYTES, report.memoryPeakBytes());
          putPresent(lease, Field.OOM_KILLED, report.oomKilled());
          if (!report.resolvers().isEmpty()) {
            lease.put(Field.RESOLVERS, new ArrayList<>(report.resolvers()));
          }
          if (report.resolversStale()) {
            lease.put(Field.RESOLVERS_STALE, true);
          }
          putPresent(lease, Field.MEMORY_LIMIT_BYTES, report.memoryLimitBytes());
          putPresent(lease, Field.DIGEST, report.digest());
          putPresent(lease, Field.MEMORY_LIMIT_GENERATION, report.memoryLimitGeneration());
          leases.add(lease);
        }
        map.put(Field.LEASES, leases);
        map.put(Field.VOLUMES, new ArrayList<>(m.volumes()));
        if (m.node() != null) {
          Map<String, Object> node = new LinkedHashMap<>();
          putPresent(node, Field.NODE_OOM_KILLS, m.node().nodeOomKills());
          putPresent(node, Field.KERNEL_OOM_KILLS, m.node().kernelOomKills());
          putPresent(node, Field.MEMORY_MAX_BYTES, m.node().memoryMaxBytes());
          putPresent(node, Field.MEMORY_TOTAL_BYTES, m.node().memoryTotalBytes());
          putPresent(node, Field.BUILDER_MEMORY_BYTES, m.node().builderMemoryBytes());
          putPresent(node, Field.BUILDER_CONCURRENT_BUILDS, m.node().builderConcurrentBuilds());
          putPresent(node, Field.MEMORY_AVAILABLE_BYTES, m.node().memoryAvailableBytes());
          putPresent(node, Field.SWAP_TOTAL_BYTES, m.node().swapTotalBytes());
          putPresent(node, Field.SWAP_FREE_BYTES, m.node().swapFreeBytes());
          putPresent(node, Field.MEMORY_PRESSURE_FULL_AVG300, m.node().memoryPressureFullAvg300());
          putPresent(node, Field.CPU_COUNT, m.node().cpuCount());
          putPresent(node, Field.CPU_LOAD1, m.node().cpuLoad1());
          putPresent(node, Field.CPU_PRESSURE_SOME_AVG10, m.node().cpuPressureSomeAvg10());
          putPresent(node, Field.IO_PRESSURE_FULL_AVG60, m.node().ioPressureFullAvg60());
          map.put(Field.NODE, node);
        }
      }
      case NodeUsage m -> {
        // qits-3963: every reading left out when null, like the inventory's node facts
        map.put(Field.TYPE, Type.USAGE);
        putPresent(map, Field.CPU_BUSY_PERCENT, m.cpuBusyPercent());
        putPresent(map, Field.CPU_COUNT, m.cpuCount());
        putPresent(map, Field.MEMORY_TOTAL_BYTES, m.memoryTotalBytes());
        putPresent(map, Field.MEMORY_AVAILABLE_BYTES, m.memoryAvailableBytes());
        putPresent(map, Field.DISK_TOTAL_BYTES, m.diskTotalBytes());
        putPresent(map, Field.DISK_USED_BYTES, m.diskUsedBytes());
      }
      case LoginState m -> {
        map.put(Field.TYPE, Type.LOGIN_STATE);
        map.put(Field.CLAUDE, m.claude().name());
        map.put(Field.KIMI, m.kimi().name());
        map.put(Field.CHECKED_AT, m.checkedAt());
        map.put(Field.VOLUME, m.volume());
      }
      case HealthChecked m -> map.putAll(HealthWire.encodeChecked(m.report()));
      case SignInProgress m -> {
        map.put(Field.TYPE, Type.SIGN_IN_PROGRESS);
        map.put(Field.SIGN_IN_ID, m.signInId());
        map.put(Field.HARNESS, m.harness());
        map.put(Field.STATE, m.state().name());
        map.put(Field.URL, m.url());
        map.put(Field.USER_CODE, m.userCode());
        map.put(Field.DETAIL, m.detail());
      }
      case DockerResult m -> {
        map.put(Field.TYPE, Type.DOCKER_RESULT);
        map.put(Field.REQUEST_ID, m.requestId().toString());
        map.put(Field.STATUS, m.status().name());
        map.put(Field.BODY, m.body());
        map.put(Field.TRUNCATED, m.truncated());
        map.put(Field.EXIT_CODE, m.exitCode());
        map.put(Field.STDERR, m.stderr());
      }
      case ExecResult m -> {
        map.put(Field.TYPE, Type.EXEC_RESULT);
        map.put(Field.REQUEST_ID, m.requestId().toString());
        map.put(Field.STATUS, m.status().name());
        map.put(Field.DETAIL, m.detail());
        map.put(Field.TEXT, m.text());
        map.put(Field.OFFSET, m.offset());
        map.put(Field.MORE, m.more());
        List<Object> execs = new ArrayList<>();
        for (ExecReport report : m.execs()) {
          Map<String, Object> exec = new LinkedHashMap<>();
          exec.put(Field.EXEC_ID, report.execId());
          exec.put(Field.STATE, report.state().name());
          exec.put(Field.EXIT_CODE, report.exitCode());
          exec.put(Field.OOM_KILLED, report.oomKilled());
          exec.put(Field.DETAIL, report.detail());
          execs.add(exec);
        }
        map.put(Field.EXECS, execs);
      }
      case ExecExited m -> {
        map.put(Field.TYPE, Type.EXEC_EXITED);
        map.put(Field.LEASE_ID, m.leaseId());
        map.put(Field.EXEC_ID, m.report().execId());
        map.put(Field.STATE, m.report().state().name());
        map.put(Field.EXIT_CODE, m.report().exitCode());
        map.put(Field.OOM_KILLED, m.report().oomKilled());
        map.put(Field.DETAIL, m.report().detail());
      }
    }
    return map;
  }

  @Override
  public SystemRunnerMessage decode(String type, Map<String, Object> map) {
    return switch (type) {
      case Type.ESTATE ->
          new Estate(
              entries(map),
              WireMaps.stringList(map, Field.PURGES),
              WireMaps.stringList(map, Field.WARM_IMAGES),
              WireMaps.stringList(map, Field.WORK_VOLUMES),
              WireMaps.str(map, Field.HOST_CLEANUP));
      case Type.PROBE_LOGIN -> new ProbeLogin();
      case Type.HEALTH_CHECK -> new HealthCheck(HealthWire.decodeCheck(map));
      case Type.SIGN_IN ->
          new SignIn(required(map, Field.SIGN_IN_ID), required(map, Field.HARNESS));
      case Type.SIGN_IN_CODE ->
          new SignInCode(required(map, Field.SIGN_IN_ID), required(map, Field.CODE));
      case Type.SIGN_IN_CANCEL -> new SignInCancel(required(map, Field.SIGN_IN_ID));
      case Type.DOCKER ->
          new Docker(
              uuid(map, Field.REQUEST_ID),
              constant(DockerOp.class, WireMaps.str(map, Field.OP), Field.OP),
              WireMaps.str(map, Field.NAME),
              integer(map, Field.TAIL),
              WireMaps.str(map, Field.SINCE),
              map.get(Field.ARGV) == null ? null : WireMaps.stringList(map, Field.ARGV),
              integer(map, Field.TIMEOUT_SECONDS),
              WireMaps.str(map, Field.GC));
      case Type.EXEC ->
          new Exec(
              uuid(map, Field.REQUEST_ID),
              constant(ExecOp.class, WireMaps.str(map, Field.OP), Field.OP),
              required(map, Field.LEASE_ID),
              WireMaps.str(map, Field.EXEC_ID),
              map.get(Field.ARGV) == null ? null : WireMaps.stringList(map, Field.ARGV),
              WireMaps.stringMap(map, Field.ENV),
              WireMaps.str(map, Field.WORKDIR),
              longValue(map, Field.OFFSET),
              WireMaps.str(map, Field.WORK_VOLUME),
              bool(map, Field.SECRET_ENV),
              map.get(Field.EXEC_IDS) == null ? null : WireMaps.stringList(map, Field.EXEC_IDS),
              secretFiles(map));
      case Type.EXEC_RESULT ->
          new ExecResult(
              uuid(map, Field.REQUEST_ID),
              constant(DockerStatus.class, WireMaps.str(map, Field.STATUS), Field.STATUS),
              WireMaps.str(map, Field.DETAIL),
              WireMaps.str(map, Field.TEXT),
              longValue(map, Field.OFFSET),
              WireMaps.boolVal(map, Field.MORE),
              execReports(map));
      case Type.EXEC_EXITED ->
          new ExecExited(
              required(map, Field.LEASE_ID),
              new ExecReport(
                  required(map, Field.EXEC_ID),
                  constant(ExecState.class, WireMaps.str(map, Field.STATE), Field.STATE),
                  integer(map, Field.EXIT_CODE),
                  bool(map, Field.OOM_KILLED),
                  WireMaps.str(map, Field.DETAIL)));
      case Type.INVENTORY ->
          new Inventory(reports(map), requiredStrings(map, Field.VOLUMES), node(map));
      case Type.USAGE ->
          new NodeUsage(
              doubleValue(map, Field.CPU_BUSY_PERCENT),
              integer(map, Field.CPU_COUNT),
              longValue(map, Field.MEMORY_TOTAL_BYTES),
              longValue(map, Field.MEMORY_AVAILABLE_BYTES),
              longValue(map, Field.DISK_TOTAL_BYTES),
              longValue(map, Field.DISK_USED_BYTES));
      case Type.LOGIN_STATE ->
          new LoginState(
              LoginPresence.fromWire(WireMaps.str(map, Field.CLAUDE)),
              LoginPresence.fromWire(WireMaps.str(map, Field.KIMI)),
              WireMaps.str(map, Field.CHECKED_AT),
              WireMaps.str(map, Field.VOLUME));
      case Type.HEALTH_CHECKED -> HealthChecked.of(HealthWire.decodeChecked(map));
      case Type.SIGN_IN_PROGRESS ->
          new SignInProgress(
              required(map, Field.SIGN_IN_ID),
              WireMaps.str(map, Field.HARNESS),
              constant(SignInState.class, WireMaps.str(map, Field.STATE), Field.STATE),
              WireMaps.str(map, Field.URL),
              WireMaps.str(map, Field.USER_CODE),
              WireMaps.str(map, Field.DETAIL));
      case Type.DOCKER_RESULT ->
          new DockerResult(
              uuid(map, Field.REQUEST_ID),
              constant(DockerStatus.class, WireMaps.str(map, Field.STATUS), Field.STATUS),
              WireMaps.str(map, Field.BODY),
              WireMaps.boolVal(map, Field.TRUNCATED),
              integer(map, Field.EXIT_CODE),
              WireMaps.str(map, Field.STDERR));
      default -> throw new IllegalArgumentException("not a target runner frame: " + type);
    };
  }

  // --- a lease entry -----------------------------------------------------------------------------

  private static Map<String, Object> entry(LeaseEntry e) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.LEASE_ID, e.leaseId());
    map.put(Field.SLOT_TYPE, e.slotType().name());
    map.put(Field.DESIRED, e.desired().name());
    map.put(Field.SPEC, e.spec() == null ? null : spec(e.spec()));
    map.put(Field.SPEC_HASH, e.specHash());
    map.put(Field.WORK_VOLUME, e.workVolume());
    if (e.adopt() == null) {
      map.put(Field.ADOPT, null);
    } else {
      Map<String, Object> adopt = new LinkedHashMap<>();
      adopt.put(Field.CONTAINER, e.adopt().container());
      adopt.put(Field.VOLUME, e.adopt().volume());
      map.put(Field.ADOPT, adopt);
    }
    if (e.generation() != 0) {
      map.put(Field.GENERATION, e.generation());
    }
    putPresent(map, Field.MEMORY, e.memory());
    putPresent(map, Field.ROLE, e.role());
    if (e.repository() != null) {
      Map<String, Object> repository = new LinkedHashMap<>();
      repository.put(Field.PROJECT_ID, e.repository().projectId());
      repository.put(Field.NAME, e.repository().name());
      map.put(Field.REPOSITORY, repository);
    }
    if (e.imageBuild() != null) {
      map.put(Field.IMAGE_BUILD, imageBuild(e.imageBuild()));
    }
    if (e.memoryGeneration() != 0) {
      map.put(Field.MEMORY_GENERATION, e.memoryGeneration());
    }
    return map;
  }

  private static LeaseEntry entry(Map<String, Object> map) {
    String leaseId = required(map, Field.LEASE_ID);
    SlotType slotType = constant(SlotType.class, WireMaps.str(map, Field.SLOT_TYPE), Field.SLOT_TYPE);
    DesiredState desired =
        constant(DesiredState.class, WireMaps.str(map, Field.DESIRED), Field.DESIRED);
    Map<String, Object> specMap = WireMaps.object(map, Field.SPEC);
    LeaseSpec spec = specMap == null ? null : spec(specMap);
    String specHash = WireMaps.str(map, Field.SPEC_HASH);
    if (desired == DesiredState.RUNNING) {
      if (spec == null) {
        throw new IllegalArgumentException(Field.SPEC + " is missing");
      }
      if (specHash == null || specHash.isBlank()) {
        throw new IllegalArgumentException(Field.SPEC_HASH + " is missing");
      }
    }
    Map<String, Object> adoptMap = WireMaps.object(map, Field.ADOPT);
    Adopt adopt =
        adoptMap == null
            ? null
            : new Adopt(WireMaps.str(adoptMap, Field.CONTAINER), WireMaps.str(adoptMap, Field.VOLUME));
    // A negative one is the record's refusal, so the frame is MALFORMED like any other.
    Long generation = longValue(map, Field.GENERATION);
    Long memoryGeneration = longValue(map, Field.MEMORY_GENERATION);
    return new LeaseEntry(
        leaseId,
        slotType,
        desired,
        spec,
        specHash,
        WireMaps.str(map, Field.WORK_VOLUME),
        adopt,
        generation == null ? 0 : generation,
        WireMaps.str(map, Field.MEMORY),
        WireMaps.str(map, Field.ROLE),
        repository(map),
        imageBuild(map),
        memoryGeneration == null ? 0 : memoryGeneration);
  }

  private static Map<String, Object> imageBuild(ImageBuild b) {
    Map<String, Object> m = new LinkedHashMap<>();
    putPresent(m, Field.WORKTREE, b.worktree());
    putPresent(m, Field.CONTEXT, b.context());
    putPresent(m, Field.DOCKERFILE_DIR, b.dockerfileDir());
    putPresent(m, Field.DOCKERFILE, b.dockerfile());
    putPresent(m, Field.TARGET, b.target());
    putPresent(m, Field.IMAGE, b.image());
    if (b.push()) {
      m.put(Field.PUSH, true);
    }
    putPresent(m, Field.OUTPUT_DIR, b.outputDir());
    if (!b.buildArgs().isEmpty()) {
      m.put(Field.BUILD_ARGS, new LinkedHashMap<>(b.buildArgs()));
    }
    if (!b.tags().isEmpty()) {
      m.put(Field.TAGS, new java.util.ArrayList<>(b.tags()));
    }
    putPresent(m, Field.CACHE_FROM, b.cacheFrom());
    if (b.cacheInline()) {
      m.put(Field.CACHE_INLINE, true);
    }
    return m;
  }

  private static ImageBuild imageBuild(Map<String, Object> map) {
    Map<String, Object> b = WireMaps.object(map, Field.IMAGE_BUILD);
    if (b == null) {
      return null;
    }
    return new ImageBuild(
        WireMaps.str(b, Field.WORKTREE),
        WireMaps.str(b, Field.CONTEXT),
        WireMaps.str(b, Field.DOCKERFILE_DIR),
        WireMaps.str(b, Field.DOCKERFILE),
        WireMaps.str(b, Field.TARGET),
        WireMaps.str(b, Field.IMAGE),
        WireMaps.boolVal(b, Field.PUSH),
        WireMaps.str(b, Field.OUTPUT_DIR),
        WireMaps.stringMap(b, Field.BUILD_ARGS),
        b.get(Field.TAGS) == null ? List.of() : WireMaps.stringList(b, Field.TAGS),
        WireMaps.str(b, Field.CACHE_FROM),
        WireMaps.boolVal(b, Field.CACHE_INLINE));
  }

  /**
   * A lease entry's {@code repository} (qits-3545): absent is none, and so is one this version
   * cannot read. The lease then runs without the mirror's objects, as before; it never makes the
   * whole estate malformed.
   */
  private static LeaseRepository repository(Map<String, Object> map) {
    Object value = map.get(Field.REPOSITORY);
    if (!(value instanceof Map<?, ?> repository)) {
      return null;
    }
    Object projectId = repository.get(Field.PROJECT_ID);
    Object name = repository.get(Field.NAME);
    if (!(projectId instanceof String p) || !(name instanceof String n)) {
      return null;
    }
    try {
      return new LeaseRepository(p, n);
    } catch (IllegalArgumentException unreadable) {
      return null;
    }
  }

  /** An exec result's {@code execs}: absent is none. */
  private static List<ExecReport> execReports(Map<String, Object> map) {
    List<ExecReport> reports = new ArrayList<>();
    if (map.get(Field.EXECS) == null) {
      return reports;
    }
    for (Map<String, Object> exec : objects(map, Field.EXECS)) {
      reports.add(
          new ExecReport(
              required(exec, Field.EXEC_ID),
              constant(ExecState.class, WireMaps.str(exec, Field.STATE), Field.STATE),
              integer(exec, Field.EXIT_CODE),
              bool(exec, Field.OOM_KILLED),
              WireMaps.str(exec, Field.DETAIL)));
    }
    return reports;
  }

  /**
   * The estate's leases. A lease of a removed slot type — {@code CI} (qits-4010) or {@code AGENT}
   * (qits-4213) — which a host before it may still send, is dropped, as if the estate did not name
   * it: the runner runs none. Every other unknown type still refuses the frame.
   */
  private static List<LeaseEntry> entries(Map<String, Object> map) {
    List<LeaseEntry> entries = new ArrayList<>();
    for (Map<String, Object> lease : objects(map, Field.LEASES)) {
      String slotType = WireMaps.str(lease, Field.SLOT_TYPE);
      if (REMOVED_CI.equals(slotType) || REMOVED_AGENT.equals(slotType)) {
        continue;
      }
      entries.add(entry(lease));
    }
    return entries;
  }

  /** The removed CI slot type's wire spelling (qits-4010). */
  private static final String REMOVED_CI = "CI";

  /** The removed AGENT slot type's wire spelling (qits-4213). */
  private static final String REMOVED_AGENT = "AGENT";

  private static List<LeaseReport> reports(Map<String, Object> map) {
    List<LeaseReport> reports = new ArrayList<>();
    for (Map<String, Object> lease : objects(map, Field.LEASES)) {
      Number exit = WireMaps.number(lease, Field.EXIT_CODE);
      reports.add(
          new LeaseReport(
              required(lease, Field.LEASE_ID),
              constant(LeaseState.class, WireMaps.str(lease, Field.STATE), Field.STATE),
              WireMaps.str(lease, Field.SPEC_HASH),
              exit == null ? null : exit.intValue(),
              WireMaps.str(lease, Field.DETAIL),
              longValue(lease, Field.OOM_KILLS),
              longValue(lease, Field.OOM_EVENTS),
              longValue(lease, Field.MEMORY_PEAK_BYTES),
              bool(lease, Field.OOM_KILLED),
              WireMaps.stringList(lease, Field.RESOLVERS),
              WireMaps.boolVal(lease, Field.RESOLVERS_STALE),
              longValue(lease, Field.MEMORY_LIMIT_BYTES),
              WireMaps.str(lease, Field.DIGEST),
              longValue(lease, Field.MEMORY_LIMIT_GENERATION)));
    }
    return reports;
  }

  /** The inventory's {@code node}: absent, null or not an object reads as null. */
  private static NodeMemory node(Map<String, Object> map) {
    Map<String, Object> node;
    try {
      node = WireMaps.object(map, Field.NODE);
    } catch (RuntimeException notAnObject) {
      return null;
    }
    if (node == null) {
      return null;
    }
    return new NodeMemory(
        longValue(node, Field.NODE_OOM_KILLS),
        longValue(node, Field.KERNEL_OOM_KILLS),
        longValue(node, Field.MEMORY_MAX_BYTES),
        longValue(node, Field.MEMORY_TOTAL_BYTES),
        longValue(node, Field.BUILDER_MEMORY_BYTES),
        integer(node, Field.BUILDER_CONCURRENT_BUILDS),
        longValue(node, Field.MEMORY_AVAILABLE_BYTES),
        longValue(node, Field.SWAP_TOTAL_BYTES),
        longValue(node, Field.SWAP_FREE_BYTES),
        doubleValue(node, Field.MEMORY_PRESSURE_FULL_AVG300),
        integer(node, Field.CPU_COUNT),
        doubleValue(node, Field.CPU_LOAD1),
        doubleValue(node, Field.CPU_PRESSURE_SOME_AVG10),
        doubleValue(node, Field.IO_PRESSURE_FULL_AVG60));
  }

  // --- the spec ----------------------------------------------------------------------------------

  private static Map<String, Object> spec(LeaseSpec s) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.IMAGE, s.image());
    map.put(Field.ENV, new LinkedHashMap<>(s.env()));
    map.put(Field.USER, s.user());
    Map<String, Object> limits = new LinkedHashMap<>();
    limits.put(Field.MEMORY, s.limits().memory());
    limits.put(Field.MEMORY_SWAP, s.limits().memorySwap());
    limits.put(Field.PIDS_LIMIT, s.limits().pidsLimit());
    limits.put(Field.CPUS, s.limits().cpus());
    limits.put(Field.OOM_SCORE_ADJ, s.limits().oomScoreAdj());
    map.put(Field.LIMITS, limits);
    if (s.mountPolicy() != null) {
      // qits-3510: left out when null, so a spec without one is the document it always was
      map.put(Field.MOUNT_POLICY, s.mountPolicy().name());
    }
    if (!s.requires().isEmpty()) {
      // qits-4172: left out when empty, so a spec without one is the document it always was
      map.put(Field.REQUIRES, s.requires());
    }
    return map;
  }

  private static LeaseSpec spec(Map<String, Object> map) {
    String image = WireMaps.str(map, Field.IMAGE);
    if (image == null || image.isBlank()) {
      throw new IllegalArgumentException(Field.SPEC + "." + Field.IMAGE + " is missing");
    }
    Map<String, Object> l = WireMaps.object(map, Field.LIMITS);
    Limits limits = Limits.NONE;
    if (l != null) {
      Number pids = WireMaps.number(l, Field.PIDS_LIMIT);
      Number oom = WireMaps.number(l, Field.OOM_SCORE_ADJ);
      limits =
          new Limits(
              WireMaps.str(l, Field.MEMORY),
              WireMaps.str(l, Field.MEMORY_SWAP),
              pids == null ? null : pids.longValue(),
              WireMaps.str(l, Field.CPUS),
              oom == null ? null : oom.intValue());
    }
    // qits-3510: absent is none; a value this version does not know is a refusal, never ignored,
    // so a runner never runs a container with less isolation than its owner asked for
    String mountPolicy = WireMaps.str(map, Field.MOUNT_POLICY);
    return new LeaseSpec(
        image,
        WireMaps.stringMap(map, Field.ENV),
        WireMaps.str(map, Field.USER),
        limits,
        mountPolicy == null
            ? null
            : constant(MountPolicy.class, mountPolicy, Field.SPEC + "." + Field.MOUNT_POLICY),
        // qits-4172: absent is none. Read as it is: a value this runner does not know fails the
        // one lease in its slot policy, never the whole frame
        map.get(Field.REQUIRES) == null ? List.of() : WireMaps.stringList(map, Field.REQUIRES));
  }

  /**
   * An exec's {@code secretFiles} (qits-3510): absent or false is false, true is true, and anything
   * else a refusal — a value that cannot be read must never start the command with its secrets in
   * its environment.
   */
  private static boolean secretFiles(Map<String, Object> map) {
    Object value = map.get(Field.SECRET_FILES);
    if (value == null) {
      return false;
    }
    if (value instanceof Boolean b) {
      return b;
    }
    throw new IllegalArgumentException("unknown " + Field.SECRET_FILES + ": " + value);
  }

  // --- readers -----------------------------------------------------------------------------------

  /** A required, non-blank string field. */
  private static String required(Map<String, Object> map, String key) {
    String value = WireMaps.str(map, key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is missing");
    }
    return value;
  }

  /** A required UUID: absent or not one is a refusal. */
  private static UUID uuid(Map<String, Object> map, String key) {
    String value = required(map, key);
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException notOne) {
      throw new IllegalArgumentException(key + " is not a uuid: " + value);
    }
  }

  /** An optional integer: absent is null, either box for a number is fine. */
  private static Integer integer(Map<String, Object> map, String key) {
    Number value = WireMaps.number(map, key);
    return value == null ? null : value.intValue();
  }

  /** An optional long: absent is null, either box for a number is fine. */
  private static Long longValue(Map<String, Object> map, String key) {
    Number value = WireMaps.number(map, key);
    return value == null ? null : value.longValue();
  }

  /** An optional double: absent is null, either box for a number is fine. */
  private static Double doubleValue(Map<String, Object> map, String key) {
    Number value = WireMaps.number(map, key);
    return value == null ? null : value.doubleValue();
  }

  /** An optional boolean: absent, or anything but a boolean, is null. */
  private static Boolean bool(Map<String, Object> map, String key) {
    return map.get(key) instanceof Boolean value ? value : null;
  }

  /** Puts {@code value} under {@code key} only when it is not null. */
  private static void putPresent(Map<String, Object> map, String key, Object value) {
    if (value != null) {
      map.put(key, value);
    }
  }

  /** An enum spelled as its constant's name; absent or unknown is a refusal, never a guess. */
  private static <E extends Enum<E>> E constant(Class<E> type, String value, String key) {
    if (value == null) {
      throw new IllegalArgumentException(key + " is missing");
    }
    try {
      return Enum.valueOf(type, value);
    } catch (IllegalArgumentException unknown) {
      throw new IllegalArgumentException("unknown " + key + ": " + value);
    }
  }

  /** A required list of strings: absent is a refusal, as {@link #objects} is. */
  private static List<String> requiredStrings(Map<String, Object> map, String key) {
    if (map.get(key) == null) {
      throw new IllegalArgumentException(key + " is missing");
    }
    return WireMaps.stringList(map, key);
  }

  /** A required list of nested objects, each a {@code Map} or a Vert.x {@code JsonObject}. */
  private static List<Map<String, Object>> objects(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (value == null) {
      throw new IllegalArgumentException(key + " is missing");
    }
    if (!(value instanceof Iterable<?> items) || value instanceof Map<?, ?>) {
      throw new IllegalArgumentException("'" + key + "' is not a list");
    }
    List<Map<String, Object>> objects = new ArrayList<>();
    for (Object item : items) {
      // WireMaps reads a nested object out of a map by key; wrapping the item reuses that reading,
      // so a JsonObject inside a JsonArray is accepted exactly as a nested one is.
      Map<String, Object> holder = new LinkedHashMap<>();
      holder.put(key, item);
      Map<String, Object> object = WireMaps.object(holder, key);
      if (object == null) {
        throw new IllegalArgumentException("'" + key + "' holds a null");
      }
      objects.add(object);
    }
    return objects;
  }
}
