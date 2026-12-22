package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainersIdentifiers;
import eu.wohlben.qits.runner.toolkit.OwnResources;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * What docker says about this runner's lease containers: one by name, or all of them by the
 * runner's own labels. The reads behind the convergence, the {@code inventory}, the session start's
 * held list and the periodic look — one argv for all of them, so they can never disagree. A copy
 * of qits-projects-desk-runner-daemon's {@code DeskContainers}, keyed on the lease id.
 *
 * <p><b>Its own inspect, not {@code ContainersDriver}'s</b> (the argv is still the driver's
 * builder, {@link DockerArgv#inspectTypeContainerFormat}), for that class's three reasons: the
 * driver's carries no labels, and the convergence needs the spec-hash and mounts labels; a docker
 * that did not answer throws here, so "could not read" never reads as "not there" (the reason
 * {@link OwnResources} lists through the process seam too); and it says {@code --type container},
 * so a volume of the same name is never answered for a container that is gone.
 *
 * <p>The same inspect reads the container's {@code --dns} servers ({@code {{json
 * .HostConfig.Dns}}}, qits-2091) — docker prints {@code null} or a JSON array of address literals,
 * read by hand since the native image carries no JSON parser — and its {@code generation} label,
 * so reporting a lease's resolvers costs no docker call of its own. It also reads the networks the
 * container is on ({@code .NetworkSettings.Networks}' names, qits-2269), so a WORKSPACE or DESK
 * lease still on {@code bridge} is reported stale from the same look.
 */
final class LeaseContainers {

  private static final Logger LOG = Logger.getLogger(LeaseContainers.class);

  /** The suffix of the label a lease container's slot type rides under. */
  static final String SLOT_TYPE_LABEL_SUFFIX = "slot-type";

  /** The suffix of the label a lease container's spec hash rides under. */
  static final String SPEC_HASH_LABEL_SUFFIX = "spec-hash";

  /** The suffix of the label a lease container's volumes ({@link TargetVolumes#mountsHash}) ride. */
  static final String MOUNTS_LABEL_SUFFIX = "mounts";

  /** The suffix of the label a lease container's {@code LeaseEntry.generation} rides under. */
  static final String GENERATION_LABEL_SUFFIX = "generation";

  /**
   * The names of the networks a container is on, each followed by a space: a network name is
   * {@code [a-zA-Z0-9][a-zA-Z0-9_.-]*}, so it never holds the space or the line's {@code |}.
   */
  static final String NETWORKS_FORMAT =
      "{{range $net, $endpoint := .NetworkSettings.Networks}}{{$net}} {{end}}";

  /** What a {@link Seen} of {@link #list} was read from (qits-4383). */
  enum Reading {
    /** Docker's answer to this listing's inspect. */
    NOW,
    /** An earlier listing's, repeated without its memory limit, as docker did not answer now. */
    EARLIER,
    /** {@code docker ps} alone, as docker never answered an inspect of it: its lease and state. */
    NEVER
  }

  /**
   * One lease container as docker reported it; {@code oomKilled} is docker's {@code
   * State.OOMKilled}, null when docker did not say (qits-1818). {@code dns} is its {@code --dns}
   * servers in order, empty when it has none or docker did not say; {@code generation} its
   * generation label, {@code 0} when it has none or the label is no number (qits-2091). {@code
   * networks} the names of the networks it is on, empty when docker did not say (qits-2269).
   */
  record Seen(
      String id,
      String leaseId,
      String status,
      int exitCode,
      String slotType,
      String specHash,
      String mounts,
      Boolean oomKilled,
      List<String> dns,
      long generation,
      List<String> networks,
      Long memoryBytes,
      Reading reading) {

    Seen {
      dns = dns == null ? List.of() : List.copyOf(dns);
      networks = networks == null ? List.of() : List.copyOf(networks);
    }

    /** A container docker answered for now. */
    Seen(
        String id,
        String leaseId,
        String status,
        int exitCode,
        String slotType,
        String specHash,
        String mounts,
        Boolean oomKilled,
        List<String> dns,
        long generation,
        List<String> networks,
        Long memoryBytes) {
      this(
          id, leaseId, status, exitCode, slotType, specHash, mounts, oomKilled, dns, generation,
          networks, memoryBytes, Reading.NOW);
    }

    /**
     * This one repeated while docker does not answer. Without the memory limit, which may have been
     * changed since: qits-system keeps the limit it knows when a report names none. {@code status}
     * is its own, or {@code running} when docker lists it as that by now.
     */
    Seen repeated(String status) {
      return new Seen(
          id, leaseId, status, exitCode, slotType, specHash, mounts, oomKilled, dns, generation,
          networks, null, Reading.EARLIER);
    }

    /** Whether docker answered for it in this listing. */
    boolean answered() {
      return reading == Reading.NOW;
    }

    /** A container read without its memory limit (qits-3601): none said. */
    Seen(
        String id,
        String leaseId,
        String status,
        int exitCode,
        String slotType,
        String specHash,
        String mounts,
        Boolean oomKilled,
        List<String> dns,
        long generation,
        List<String> networks) {
      this(
          id, leaseId, status, exitCode, slotType, specHash, mounts, oomKilled, dns, generation,
          networks, null);
    }

    /** A container read without its networks: none said. */
    Seen(
        String id,
        String leaseId,
        String status,
        int exitCode,
        String slotType,
        String specHash,
        String mounts,
        Boolean oomKilled,
        List<String> dns,
        long generation) {
      this(
          id, leaseId, status, exitCode, slotType, specHash, mounts, oomKilled, dns, generation,
          List.of());
    }

    /** A container read without its resolvers and generation: none, and {@code 0}. */
    Seen(
        String id,
        String leaseId,
        String status,
        int exitCode,
        String slotType,
        String specHash,
        String mounts,
        Boolean oomKilled) {
      this(
          id, leaseId, status, exitCode, slotType, specHash, mounts, oomKilled, List.of(), 0,
          List.of());
    }

    boolean running() {
      return "running".equals(status);
    }

    /**
     * Neither running nor done. Only {@code exited} is an end: a container that is {@code created},
     * {@code removing} or {@code dead} may never have run, though docker reports exit code 0 for it.
     */
    boolean starting() {
      return !running() && !"exited".equals(status);
    }

    /** Whether docker removes it, or tried to: nothing of it can be started again. */
    boolean goes() {
      return "removing".equals(status) || "dead".equals(status);
    }

    /** Whether nothing of it runs: not so for {@code paused} and {@code restarting}. */
    boolean stopped() {
      return "created".equals(status) || "exited".equals(status) || goes();
    }
  }

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final String format;

  LeaseContainers(RunnerIdentity identity, String targetId, RunnerDocker docker) {
    this.identity = identity;
    this.targetId = targetId;
    this.docker = docker;
    this.format =
        "{{.Id}}|{{.State.Status}}|{{.State.ExitCode}}|{{index .Config.Labels \""
            + identity.workLabel()
            + "\"}}|{{index .Config.Labels \""
            + slotTypeLabel(identity)
            + "\"}}|{{index .Config.Labels \""
            + specHashLabel(identity)
            + "\"}}|{{index .Config.Labels \""
            + mountsLabel(identity)
            + "\"}}|{{.State.OOMKilled}}|{{json .HostConfig.Dns}}|{{index .Config.Labels \""
            + generationLabel(identity)
            + "\"}}|"
            + NETWORKS_FORMAT
            + "|{{.HostConfig.Memory}}";
  }

  /** {@code qits.system.runner.slot-type}. */
  static String slotTypeLabel(RunnerIdentity identity) {
    return identity.driverNamespace() + SLOT_TYPE_LABEL_SUFFIX;
  }

  /** {@code qits.system.runner.spec-hash}: own-namespace, so only the runner writes it. */
  static String specHashLabel(RunnerIdentity identity) {
    return identity.driverNamespace() + SPEC_HASH_LABEL_SUFFIX;
  }

  /** {@code qits.system.runner.mounts}: the volumes the container was run with, hashed. */
  static String mountsLabel(RunnerIdentity identity) {
    return identity.driverNamespace() + MOUNTS_LABEL_SUFFIX;
  }

  /**
   * {@code qits.system.runner.generation}: the owner's {@code LeaseEntry.generation} the container
   * was run under, written only when it is above {@code 0} (qits-2091).
   */
  static String generationLabel(RunnerIdentity identity) {
    return identity.driverNamespace() + GENERATION_LABEL_SUFFIX;
  }

  /** The inspect's {@code --format} template, one {@code |}-separated line per container. */
  String format() {
    return format;
  }

  /** The inspect every read here makes, of a name this runner derived or an id docker listed. */
  List<String> inspectArgv(String nameOrId) {
    return DockerArgv.inspectTypeContainerFormat(docker.binary(), nameOrId, format);
  }

  /**
   * The container under {@code name}, or empty when docker has none. Asked under {@link
   * #INSPECT_DEADLINE}, as every other lease waits meanwhile (qits-4383).
   *
   * @throws IllegalStateException when docker did not answer, or answered something unreadable
   */
  Optional<Seen> inspect(String name) {
    RunnerDocker.Result answered = docker.run(inspectArgv(name), inspectDeadline(docker));
    if (!answered.ok()) {
      if (!answered.timedOut() && TargetVolumes.absent(answered.detail())) {
        return Optional.empty();
      }
      throw new IllegalStateException(
          "docker did not answer an inspect of " + name + ": " + answered.detail());
    }
    String line = answered.stdout().strip();
    if (line.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        parse(line)
            .orElseThrow(
                () -> new IllegalStateException("docker answered an unreadable inspect of " + name)));
  }

  /**
   * Whether docker has any container under {@code name} at all — a retired runner's, which carries
   * none of this runner's labels. Throws when docker could not say.
   */
  boolean exists(String name) {
    RunnerDocker.Result answered =
        docker.run(
            DockerArgv.inspectTypeContainerFormat(docker.binary(), name, "{{.Id}}"),
            inspectDeadline(docker));
    if (answered.ok()) {
      return !answered.stdout().isBlank();
    }
    if (!answered.timedOut() && TargetVolumes.absent(answered.detail())) {
      return false;
    }
    throw new IllegalStateException(
        "docker did not answer an inspect of " + name + ": " + answered.detail());
  }

  /** How long one container's inspect may hold up a report or a convergence (qits-4383). */
  static final Duration INSPECT_DEADLINE = Duration.ofSeconds(10);

  /** How many inspects of one listing may go unanswered before the rest is not asked any more. */
  static final int UNANSWERED_MAX = 3;

  /** {@link #INSPECT_DEADLINE}, or docker's own deadline when that is shorter. */
  static Duration inspectDeadline(RunnerDocker docker) {
    return INSPECT_DEADLINE.compareTo(docker.deadline()) < 0 ? INSPECT_DEADLINE : docker.deadline();
  }

  /** The containers as the listings last read them, by the id docker lists. */
  private final Map<String, Seen> known = new ConcurrentHashMap<>();

  /** The containers docker did not answer for when last asked, and in which order that was. */
  private final Map<String, Long> unanswered = new ConcurrentHashMap<>();

  private final AtomicLong asked = new AtomicLong();

  /**
   * Every lease container of this runner, running or not: listed by {@code
   * label=qits.system.runner=<id>} and the work label, each inspected. A container that went
   * between the listing and its inspect is simply not in the answer.
   *
   * <p><b>One container cannot hold it up</b> (qits-4383): docker answers no inspect of a container
   * it is busy with. One not answered within {@link #INSPECT_DEADLINE} is never left out, as a lease
   * that is missing reads as ended: it is answered as last read ({@link Seen#repeated}), or as
   * running when {@code docker ps} lists it so, or, never read before, as {@code docker ps} lists
   * it, {@code running} or else {@code created}. After
   * {@link #UNANSWERED_MAX} of them the rest is answered that way without being asked; those that
   * did not answer are asked last the next time, so they keep nobody else from being read.
   *
   * @throws IllegalStateException when docker did not answer the listing, or refused an inspect —
   *     never read as an empty node
   */
  List<Seen> list() {
    Map<String, String[]> listed = new LinkedHashMap<>();
    for (String line :
        ps(
            identity.workLabel(),
            "{{.ID}}|{{.State}}|{{.Label \"" + identity.workLabel() + "\"}}")) {
      String[] fields = line.split("\\|", -1);
      listed.put(fields[0], fields);
    }
    Map<String, Long> order = Map.copyOf(unanswered);
    List<String> ids = new ArrayList<>(listed.keySet());
    ids.sort(Comparator.comparingLong(id -> order.getOrDefault(id, 0L)));
    Duration deadline = inspectDeadline(docker);
    List<Seen> seen = new ArrayList<>();
    int silent = 0;
    for (String id : ids) {
      if (silent < UNANSWERED_MAX) {
        RunnerDocker.Result answered = docker.run(inspectArgv(id), deadline);
        if (!answered.timedOut()) {
          if (!answered.ok() && !TargetVolumes.absent(answered.detail())) {
            throw new IllegalStateException(
                "docker did not answer an inspect of " + id + ": " + answered.detail());
          }
          unanswered.remove(id);
          Optional<Seen> read = answered.ok() ? parse(answered.stdout().strip()) : Optional.empty();
          if (read.isPresent()) {
            known.put(id, read.get());
            seen.add(read.get());
          } else {
            known.remove(id);
          }
          continue;
        }
        silent++;
        if (unanswered.put(id, asked.incrementAndGet()) == null) {
          LOG.warnf(
              "system-runner reports container %s as last known: %s", id, answered.detail());
        }
      }
      seen.add(notAnswered(id, listed.get(id)));
    }
    known.keySet().retainAll(listed.keySet());
    unanswered.keySet().retainAll(listed.keySet());
    return seen;
  }

  private Seen notAnswered(String id, String[] fields) {
    Seen before = known.get(id);
    boolean running = fields.length > 1 && "running".equals(value(fields[1]));
    if (before != null && before.reading() != Reading.NEVER) {
      Seen repeated = before.repeated(running ? "running" : before.status());
      known.put(id, repeated);
      return repeated;
    }
    String leaseId = fields.length > 2 ? value(fields[2]) : "";
    if (leaseId.isEmpty()) {
      throw new IllegalStateException("docker did not say whose container " + id + " is");
    }
    Seen listed =
        new Seen(
            id, leaseId, running ? "running" : "created", -1, null, null, null, null, List.of(), 0,
            List.of(), null, Reading.NEVER);
    known.put(id, listed);
    return listed;
  }

  /** Whether the last listing had a running container of {@code leaseId}. */
  boolean lastSeenRunning(String leaseId) {
    return known.values().stream().anyMatch(s -> s.running() && leaseId.equals(s.leaseId()));
  }

  /**
   * The ids of {@code leaseId}'s containers, as docker lists them.
   *
   * @throws IllegalStateException when docker did not answer
   */
  List<String> of(String leaseId) {
    return ps(identity.workLabel() + "=" + leaseId, "{{.ID}}");
  }

  /**
   * The ids of this runner's containers that belong to no lease: its helpers, or what they left.
   *
   * @throws IllegalStateException when docker did not answer
   */
  Set<String> outsideLeases() {
    Set<String> ids = new HashSet<>(ps(null, "{{.ID}}"));
    ps(identity.workLabel(), "{{.ID}}").forEach(ids::remove);
    return ids;
  }

  /** This runner's containers, running or not, with {@code label} too when it is not null. */
  private List<String> ps(String label, String format) {
    List<String> filters = new ArrayList<>();
    filters.add(
        SwarmArgv.labelFilter(
            identity.ownerLabel(), ContainersIdentifiers.requireReference("runner", targetId)));
    if (label != null) {
      filters.add(SwarmArgv.labelFilter(label));
    }
    RunnerDocker.Result listed = docker.run(DockerArgv.ps(docker.binary(), true, filters, format));
    if (!listed.ok()) {
      throw new IllegalStateException("could not list the lease containers: " + listed.detail());
    }
    return listed.stdout().lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
  }

  /**
   * {@code
   * <id>|<status>|<exitCode>|<leaseId>|<slotType>|<specHash>|<mounts>|<oomKilled>|<dns>|<generation>|<networks>|<memory>};
   * empty when it is not a lease container. A label the container lacks reads as null, and so does
   * an {@code oomKilled} that is neither {@code true} nor {@code false}; a {@code dns} that is not
   * a JSON array of strings reads as none, a generation that is no non-negative number as {@code
   * 0}, the networks space-separated names. Fields missing at the end — a line of a shorter format
   * — read the same way, the networks as none said.
   */
  static Optional<Seen> parse(String line) {
    String[] fields = line.split("\\|", -1);
    if (fields.length < 4) {
      return Optional.empty();
    }
    String leaseId = value(fields[3]);
    if (leaseId.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new Seen(
            value(fields[0]),
            leaseId,
            value(fields[1]).toLowerCase(Locale.ROOT),
            exitCode(value(fields[2])),
            nullable(fields, 4),
            nullable(fields, 5),
            nullable(fields, 6),
            bool(nullable(fields, 7)),
            dns(nullable(fields, 8)),
            generation(nullable(fields, 9)),
            networks(nullable(fields, 10)),
            memoryBytes(nullable(fields, 11))));
  }

  /**
   * {@code {{.HostConfig.Memory}}} (qits-3601): the container's memory limit in bytes; null for
   * none ({@code 0}), absent, or not a number.
   */
  static Long memoryBytes(String value) {
    if (value == null) {
      return null;
    }
    try {
      long bytes = Long.parseLong(value);
      return bytes > 0 ? bytes : null;
    } catch (NumberFormatException notANumber) {
      return null;
    }
  }

  /**
   * {@code {{json .HostConfig.Dns}}} read by hand: {@code null}, {@code []} or {@code ["a","b"]}.
   * Anything else — a template docker did not fill, an element that is not a plain string — is
   * none: the report then says the lease has no resolvers of its own, never ones it does not have.
   */
  static List<String> dns(String json) {
    if (json == null) {
      return List.of();
    }
    String s = json.strip();
    if (!s.startsWith("[") || !s.endsWith("]")) {
      return List.of();
    }
    String inner = s.substring(1, s.length() - 1).strip();
    if (inner.isEmpty()) {
      return List.of();
    }
    List<String> servers = new ArrayList<>();
    for (String element : inner.split(",", -1)) {
      String e = element.strip();
      if (e.length() < 2 || !e.startsWith("\"") || !e.endsWith("\"")) {
        return List.of();
      }
      String server = e.substring(1, e.length() - 1);
      if (server.isEmpty() || server.indexOf('"') >= 0 || server.indexOf('\\') >= 0) {
        return List.of();
      }
      servers.add(server);
    }
    return List.copyOf(servers);
  }

  /** The space-separated network names of {@link #NETWORKS_FORMAT}; none when docker said none. */
  static List<String> networks(String names) {
    if (names == null) {
      return List.of();
    }
    List<String> networks = new ArrayList<>();
    for (String name : names.strip().split("\\s+")) {
      if (!name.isEmpty() && !networks.contains(name)) {
        networks.add(name);
      }
    }
    return List.copyOf(networks);
  }

  /** The generation label: absent, not a number or negative is {@code 0}. */
  static long generation(String value) {
    if (value == null) {
      return 0;
    }
    try {
      return Math.max(0, Long.parseLong(value.strip()));
    } catch (NumberFormatException notANumber) {
      return 0;
    }
  }

  private static Boolean bool(String value) {
    if ("true".equalsIgnoreCase(value)) {
      return Boolean.TRUE;
    }
    if ("false".equalsIgnoreCase(value)) {
      return Boolean.FALSE;
    }
    return null;
  }

  private static String nullable(String[] fields, int at) {
    if (fields.length <= at) {
      return null;
    }
    String v = value(fields[at]);
    return v.isEmpty() ? null : v;
  }

  private static String value(String field) {
    String v = field.strip();
    return "<no value>".equals(v) ? "" : v;
  }

  /** The map path prints a JSON number, which may come back as {@code 137} or {@code 137.0}. */
  private static int exitCode(String value) {
    if (value.isEmpty()) {
      return -1;
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException notAnInt) {
      try {
        return (int) Double.parseDouble(value);
      } catch (NumberFormatException notANumber) {
        return -1;
      }
    }
  }
}
