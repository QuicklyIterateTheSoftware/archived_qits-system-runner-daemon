package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.systemrunner.LeaseLauncher.ShrinkWait;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.ExecState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.SecretKeys;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * Commands in a running RELEASE lease (qits-3601): the {@code exec} frame. qits-release runs the
 * steps of one request one after another in one long-lived container, and the work every request
 * shares in the target's preparer; each is a command started, read and maybe cancelled here.
 *
 * <p><b>How a command runs.</b> A {@code START} is one {@code docker exec -i} of {@link #START}.
 * The command, its workdir and its environment reach it on stdin as base64 of their UTF-8 bytes:
 * never on a command line (the host's process list, and the runner's locale) and never in a file. The script exports it, makes
 * {@code <prefix><execId>/} and starts the command in the background in its own process group.
 * That shell writes the command's stdout and stderr to {@code log} (mode 0600), then its exit code
 * and the lease's OOM kill count to {@code exit}. The {@code docker exec} ends at once; the command
 * lives on under the container's init. The values live in the command's own process environment,
 * and in this class's memory only to redact them from its log.
 *
 * <p><b>Secrets as files</b> (qits-3510). A START whose frame says {@link Exec#secretFiles()} sends
 * every variable {@link SecretKeys} names secret as an {@code @s} line instead: START writes it to
 * {@code /dev/shm/qits-exec.<execId>/<KEY>} (directory 0700, file 0400), unsets {@code KEY} (a
 * value the container itself carries included) and exports {@code <KEY>_FILE} naming the file. The
 * value then reaches no process's environment, START's own included: it arrives on stdin and lives
 * only in the shell's unexported variables while it is written, by the shell's builtin {@code
 * printf}. Refused with exit 73 when {@code /dev/shm} is not a tmpfs, so a secret never reaches a
 * disk. {@link #INNER} removes the directory when the command ends, and {@link #CANCEL} when it is
 * cancelled. Without the flag every variable is exported as before.
 *
 * <p><b>Who a command runs as.</b> As the container's user, in {@code /work/<work key>} (or {@code
 * /tmp} in the preparer for no request), unless the frame names a workdir. A request's lease sees
 * its directory there as in the preparer, and at {@code /workspace} too; one whose key is not
 * {@code rel-<word>} runs in {@code /workspace}. Repository code is trusted (the owner's ruling of 2026-12-09): there
 * is no wall between requests, and a request's lease may take a secret too.
 *
 * <p><b>Files</b>: the command's directory is 0711, its log 0600, the state files ({@code oom0},
 * {@code limit}, {@code pid}, {@code exit}) 0644; the command itself runs under umask 022.
 *
 * <p><b>States</b> are read for the commands qits-system names, never by listing {@code /tmp}. They
 * come from the files: {@code exit} is EXITED; else a {@code cancelled} marker is
 * CANCELLED; else a live pid is RUNNING; else FAILED (its shell died without an exit record). A
 * container that was recreated has an empty {@code /tmp}, so its old commands are simply not
 * reported, and qits-system reads that as FAILED.
 *
 * <p><b>A log page is redacted, and fails closed.</b> Every value of a secret variable is replaced
 * with {@code ***}, across page boundaries too: a page is read with the longest secret's length
 * before and after it, and a page never ends inside a secret. A command started with a secret
 * whose values this runner no longer holds (it restarted) has its log withheld.
 *
 * <p><b>Only into a lease of the estate</b> that is RELEASE and RUNNING, by the name the runner
 * derives from the lease id: a frame names a lease, never a container.
 *
 * <p>Plain and synchronous: the domain runs {@link #answer} off the socket's thread. Nothing here
 * throws — an exception is a {@code FAILED} answer naming it.
 */
final class LeaseExecs {

  private static final Logger LOG = Logger.getLogger(LeaseExecs.class);

  /** Where each command's files live in the container: {@code <this><execId>/}, in {@code /tmp}. */
  static final String BASE = "/tmp/qits-exec.";

  /**
   * Where a command's secret files live in the container (qits-3510): {@code <this><execId>/}, in
   * the container's own tmpfs {@code /dev/shm}.
   */
  static final String SHM = "/dev/shm/qits-exec.";

  /** START's exit code when a secret file would not land in a tmpfs (qits-3510). */
  static final int NO_TMPFS = 73;

  /** A log page's cap, in bytes. */
  static final int PAGE_BYTES = 256 * 1024;

  /** How long a cancel waits after TERM before it sends KILL. */
  static final int CANCEL_GRACE_SECONDS = 10;

  /** How long a cancel waits after KILL for the processes to be gone (qits-4348). */
  static final int CANCEL_SETTLE_SECONDS = 2;

  /**
   * How long docker may take over one look before a smaller limit, or one step that clears the way
   * for it (qits-4348): a container that hangs holds nothing up for longer.
   */
  static final Duration LOOK_DEADLINE = Duration.ofSeconds(8);

  /** How long a lease whose look timed out is left alone, doubled each time up to {@link #BACKOFF_MAX}. */
  static final Duration BACKOFF = Duration.ofSeconds(30);

  static final Duration BACKOFF_MAX = Duration.ofMinutes(5);

  /** A look older than this no longer allows a smaller limit. */
  static final Duration LOOK_VALID = Duration.ofSeconds(5);

  /** How long a START waits for a smaller limit being set in its lease. */
  static final Duration START_WAIT = Duration.ofSeconds(10);

  /**
   * What must stay free below a smaller limit (qits-4348), as the kernel cannot always drop at once
   * what it counts as reclaimable. An idle release container needs about 4 MiB (a fresh one peaks at
   * that), so it passes the 128 MiB floor with some 90 to spare.
   */
  static final long SHRINK_MARGIN = 32L << 20;

  /**
   * The variable START marks a command's processes with (qits-4348): its directory, which ends in
   * its id. A process keeps it in {@code /proc/<pid>/environ} whatever its parent, group and
   * session become.
   */
  static final String MARKER = "QITS_EXEC_DIR";

  /** The container's own cgroup v2 directory, as a process in it sees it. */
  static final String CGROUP = "/sys/fs/cgroup";

  /** An exec id: a word that can be a directory name. */
  static final Pattern EXEC_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

  /**
   * A release work key a command may name in the preparer: {@code rel-} and a word, so it can be
   * one path segment and never climb out ({@code /}, {@code ..}).
   */
  static final Pattern WORK_KEY = Pattern.compile("rel-[A-Za-z0-9][A-Za-z0-9_-]{0,95}");

  /** An environment key a shell can export. */
  static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

  /** What a redacted secret reads as. */
  static final String REDACTED = DockerOperations.REDACTED;

  /**
   * The inner shell: {@code sh -c INNER qits-exec-run <dir> <workdir> <secrets dir> <command…>}.
   * Its command line carries no environment value. It runs the command in {@code workdir}, stdout
   * and stderr to the log, removes the command's secret files ({@code secrets dir}, empty when it
   * has none; qits-3510), then writes {@code <exit code> <oom kills>} to {@code exit} through a
   * rename, so a reader never sees half a record.
   */
  static final String INNER =
      """
      d=$1; wd=$2; s=$3; shift 3
      umask 022
      oom() {
        v=0
        if [ -r /sys/fs/cgroup/memory.events ]; then
          while read -r k c; do [ "$k" = oom_kill ] && v=$c; done < /sys/fs/cgroup/memory.events
        fi
        echo "$v"
      }
      if cd "$wd" 2>>"$d/log"; then
        "$@" </dev/null >>"$d/log" 2>&1
        rc=$?
      else
        echo "qits: cannot enter $wd" >>"$d/log"
        rc=126
      fi
      [ -z "$s" ] || rm -rf -- "$s"
      printf '%s %s\\n' "$rc" "$(oom)" > "$d/exit.tmp" && chmod 0644 "$d/exit.tmp" \\
        && mv "$d/exit.tmp" "$d/exit"
      """;

  /**
   * The shell function that reads process {@code $1}'s {@link #MARKER} into {@code mark}, empty when
   * it has none or it may not be read. The environment is split at its NULs, so another variable's
   * value never reads as the marker; by {@code tr} and {@code sed}, as dash takes seconds to match
   * a pattern in a long value.
   */
  private static final String MARK =
      """
      mark() {
        mark=$(exec 2>/dev/null; tr '\\012\\000' '\\040\\012' < "/proc/$1/environ" \\
          | sed -n '/^QITS_EXEC_DIR=/{s///p;q;}')
      }
      """;

  /**
   * The shell functions that bound a wait by the clock, as a scan of a busy node's processes takes
   * time too: {@code within <seconds>} is whether less than that passed since {@code from}, a
   * reading of {@code clock} in hundredths, and {@code nap} sleeps a fifth of a second.
   */
  private static final String NAP =
      """
      clock() { read -r up _ < /proc/uptime; up=${up%.*}${up#*.}; }
      within() { clock; [ "$((up - from))" -lt "$(($1 * 100))" ]; }
      nap() { sleep 0.2 2>/dev/null || sleep 1; }
      """;

  /**
   * {@code sh -c START qits-exec <inner> <dir> <secrets dir> <cgroup>}, with all else on stdin (see {@link
   * #stdinOf}): the workdir, the command and its environment. No byte of them is on a command line, so neither a
   * secret nor the runner's locale can touch them. Export the environment, make the command's
   * directory (0711; its log 0600, the state files 0644, so the container's user reads the states
   * of every command and only its own user the log), note the OOM kill count and the memory limit it starts under ({@code limit}, qits-4348), and start {@link #INNER} in the background as its
   * own process group: {@code setsid} where the image has it, else the shell's job control ({@code
   * set -m}), which busybox refuses without a terminal. Exit 71 when the id is taken, 72 when a
   * value is not base64. {@link #MARKER} is exported last, so the frame's environment cannot name
   * another. An {@code @s KEY=<value>} line (qits-3510) is a secret written to a file
   * in {@code secrets dir} instead of exported: the first one makes that directory (0700), once the
   * filesystem holding it is found to be a tmpfs by the longest mount point in {@code
   * /proc/mounts} above it — else exit 73, before any value is written. Each file is 0400; {@code
   * KEY} is unset and {@code KEY_FILE} names the file. A START that fails removes the directory.
   */
  static final String START =
      """
      inner=$1; d=$2; s=$3; cg=$4; shift 4
      umask 077
      dec() { printf '%s' "$1" | base64 -d && printf x; }
      sd=
      fail() { [ -z "$sd" ] || rm -rf -- "$sd"; exit "$1"; }
      shm() {
        [ -z "$sd" ] || return 0
        p=${s%/*}; m=; t=
        while read -r _ mp fs _; do
          case $p/ in
            "${mp%/}"/*) if [ "${#mp}" -ge "${#m}" ]; then m=$mp; t=$fs; fi ;;
          esac
        done < /proc/mounts
        if [ "$t" != tmpfs ]; then
          echo "qits: $p is not a tmpfs (${t:-no filesystem}), so a secret file would reach a disk" >&2
          exit 73
        fi
        mkdir "$s" || exit 71
        sd=$s
        chmod 0700 "$sd" || fail 74
      }
      wd=/
      set --
      while IFS= read -r line; do
        case $line in
          '@w '*) v=$(dec "${line#@w }") || fail 72; wd=${v%x} ;;
          '@a '*) v=$(dec "${line#@a }") || fail 72; set -- "$@" "${v%x}" ;;
          '@u '*) unset "${line#@u }" ;;
          '@s '*)
            l=${line#@s }; k=${l%%=*}
            v=$(dec "${l#*=}") || fail 72
            shm
            ( umask 0377; printf '%s' "${v%x}" > "$sd/$k" ) || fail 74
            v=
            unset "$k"
            export "${k}_FILE=$sd/$k" ;;
          *) v=$(dec "${line#*=}") || fail 72; export "${line%%=*}=${v%x}" ;;
        esac
      done
      mkdir "$d" || fail 71
      chmod 0711 "$d"
      v=0
      if [ -r /sys/fs/cgroup/memory.events ]; then
        while read -r k c; do [ "$k" = oom_kill ] && v=$c; done < /sys/fs/cgroup/memory.events
      fi
      echo "$v" > "$d/oom0" && chmod 0644 "$d/oom0"
      if [ -r "$cg/memory.max" ]; then
        read -r v < "$cg/memory.max"
        echo "$v" > "$d/limit" && chmod 0644 "$d/limit"
      fi
      : > "$d/log"
      export "QITS_EXEC_DIR=$d"
      if command -v setsid >/dev/null 2>&1; then
        setsid sh -c "$inner" qits-exec-run "$d" "$wd" "$sd" "$@" </dev/null >/dev/null 2>&1 &
      else
        set -m 2>/dev/null
        sh -c "$inner" qits-exec-run "$d" "$wd" "$sd" "$@" </dev/null >/dev/null 2>&1 &
      fi
      echo $! > "$d/pid.tmp" && chmod 0644 "$d/pid.tmp" && mv "$d/pid.tmp" "$d/pid"
      """;

  /**
   * {@code sh -c STATES qits-exec <prefix> <execId>…}: one line per named command that has a
   * directory, {@code <id> <uid> EXITED <rc> <oom before> <oom after>}, {@code <id> <uid>
   * CANCELLED}, {@code <id> <uid> RUNNING} or {@code <id> <uid> FAILED}; {@code uid} is the user it
   * runs as, its directory's owner. The ids come from qits-system, checked against {@link #EXEC_ID}
   * before they are passed: the script never lists {@code /tmp}, where any user can make a
   * directory. Each state file is read one line at a time and never through a link, so what a
   * command writes there can never add a line for another.
   *
   * <p>A command writes {@code exit} and then ends, so one whose process is gone is looked at for
   * its {@code exit} once more before it is FAILED: it may have ended since the first look
   * (qits-4727). An {@code exit} without a number is no exit code: an empty one read as a success.
   * {@link #START} moves {@code pid} into place, so it is there in full or not at all.
   */
  static final String STATES =
      """
      p=$1; shift
      ended() {
        [ -f "$d/exit" ] && [ ! -L "$d/exit" ] || return 1
        rc=; o1=
        read -r rc o1 _ < "$d/exit"
        case "$rc" in ''|*[!0-9]*) return 1 ;; esac
        o0=0
        [ -f "$d/oom0" ] && [ ! -L "$d/oom0" ] && read -r o0 _ < "$d/oom0"
        echo "$id $u EXITED $rc ${o0:-0} ${o1:-0}"
      }
      for id in "$@"; do
        d=$p$id
        [ -d "$d" ] && [ ! -L "$d" ] || continue
        set -- $(ls -ldn "$d")
        u=$3
        if ended; then
          :
        elif [ -f "$d/cancelled" ]; then
          echo "$id $u CANCELLED"
        elif [ ! -f "$d/pid" ] || [ -L "$d/pid" ]; then
          echo "$id $u RUNNING"
        else
          pid=
          read -r pid _ < "$d/pid"
          case "$pid" in
            ''|*[!0-9]*) echo "$id $u FAILED" ;;
            *)
              if [ -d "/proc/$pid" ]; then
                echo "$id $u RUNNING"
              elif ended; then
                :
              elif [ -f "$d/cancelled" ]; then
                echo "$id $u CANCELLED"
              else
                echo "$id $u FAILED"
              fi ;;
          esac
        fi
      done
      """;

  /**
   * {@code sh -c PAGE qits-exec <dir> <from> <bytes>}, as the command's user: the log's size on the
   * first line, then at most {@code bytes} of it from {@code from}, in base64. Exit 3 when there is
   * no such command.
   */
  static final String PAGE =
      """
      f=$1/log
      [ -f "$f" ] || exit 3
      wc -c < "$f"
      tail -c +$(($2 + 1)) "$f" | head -c "$3" | base64
      """;

  /**
   * The shell function both {@link #CANCEL} and {@link #SHRINK} find a command's processes with
   * (qits-4348). {@code scan} reads {@code /proc} once: {@code known} — {@code " <pid>:<start
   * time> "}… — becomes the live processes that were in it, are in the process group or session
   * {@code lead}, descend from one of those, or carry the {@link #MARKER} of the command's
   * directory {@code d}, and {@code out} those of them outside the group. So a child that made a
   * session of its own is found, by its marker even when its parent ended long before. A command
   * an older runner started has no marker: its children are found while their parent lives, and
   * kept once found. {@code plain} are the processes already seen to carry no such marker, each
   * read once; the caller empties it for another {@code d}. A zombie holds no memory and is not
   * counted, unless other threads of it live.
   */
  private static final String SCAN =
      MARK
          + """
      scan() {
        rp=') '; all=
        for f in /proc/[0-9]*/stat; do
          { read -r l < "$f"; } 2>/dev/null || continue
          f=${f#/proc/}
          set -- ${l##*"$rp"}
          case $1 in Z|X) [ "${18:-0}" -gt 1 ] || continue ;; esac
          all="$all ${f%/stat}:$2:$3:$4:${20}"
        done
        was=$known; known=' '; more=1
        while [ -n "$more" ]; do
          more=
          for e in $all; do
            q=${e%%:*}; t=${e##*:}; r=${e#*:}
            pp=${r%%:*}; r=${r#*:}; pg=${r%%:*}; r=${r#*:}; ss=${r%%:*}
            case $known in *" $q:$t "*) continue ;; esac
            if [ "$pg" != "$lead" ] && [ "$ss" != "$lead" ]; then
              case $was in
                *" $q:$t "*) ;;
                *) case $known in *" $pp:"*) ;; *) continue ;; esac ;;
              esac
            fi
            known="$known$q:$t "; more=1
          done
          [ -z "$more" ] || continue
          for e in $all; do
            q=${e%%:*}; t=${e##*:}
            case "$known$plain" in *" $q:$t "*) continue ;; esac
            mark "$q"
            if [ "$mark" = "$d" ] && [ "$q" != 1 ]; then
              known="$known$q:$t "; more=1
            else
              plain="$plain$q:$t "
            fi
          done
        done
        out=
        for e in $all; do
          q=${e%%:*}; r=${e#*:}; r=${r#*:}
          case $known in *" $q:${e##*:} "*) [ "${r%%:*}" = "$lead" ] || out="$out $q" ;; esac
        done
      }
      """;

  /**
   * {@code sh -c CANCEL qits-exec <dir> <grace> <secrets dir> <settle>}, as the command's user:
   * mark it cancelled, TERM its process group and every other process of it ({@link #SCAN}),
   * wait up to {@code grace} seconds, then KILL what is left and wait up to {@code settle} seconds
   * for it to be gone (qits-4348): a killed process frees its memory only as it exits. The
   * processes are noted in {@code procs} before the first signal, so that {@link #SHRINK} still
   * knows them once their parent is dead; {@code gone} is made when none is left, else {@code left
   * <count>} is printed. Nothing when it already ended. Its secret files (qits-3510) are removed
   * whatever it found: a KILL leaves {@link #INNER} no chance to. Exit 3 when there is no such
   * command.
   */
  static final String CANCEL =
      SCAN
          + NAP
          + """
      d=$1; grace=$2; s=$3; settle=$4
      [ -d "$d" ] || exit 3
      trap 'rm -rf -- "$s"' EXIT
      [ -f "$d/exit" ] && exit 0
      [ -f "$d/pid" ] || exit 0
      lead=$(cat "$d/pid")
      : > "$d/cancelled"
      known=' '; plain=' '
      [ -f "$d/procs" ] && read -r known < "$d/procs" && known=" $known "
      note() { scan; echo "$known" > "$d/procs.tmp" && mv "$d/procs.tmp" "$d/procs"; }
      send() {
        kill -s "$1" -- "-$lead" 2>/dev/null
        for q in $out; do kill -s "$1" "$q" 2>/dev/null; done
      }
      clock; from=$up
      note
      send TERM
      while note; [ "$known" != ' ' ] && within "$grace"; do nap; done
      if [ "$known" != ' ' ]; then
        clock; from=$up
        send KILL
        nap
        while note; [ "$known" != ' ' ] && within "$settle"; do send KILL; nap; done
      fi
      if [ "$known" = ' ' ]; then
        : > "$d/gone"
      else
        set -- $known
        echo "left $#"
      fi
      exit 0
      """;

  /**
   * {@code sh -c SHRINK qits-exec <prefix> <cgroup>} (qits-4348): what a smaller memory limit
   * waits for. One {@code left <id> <count>} line per cancelled command with live processes — read
   * from the files, so a runner that restarted since the cancel still knows — and one {@code runs
   * <id> <limit>} line per command that runs, with the memory limit it started under ({@code -}
   * when START noted none) — then {@code need
   * <bytes>}, the container's memory the kernel cannot simply drop: all of {@code memory.current}
   * but the clean page cache and the reclaimable slab, so a tmpfs file and a page not yet written
   * back count — and {@code unwritten <bytes>}, how much of it are such pages. Neither line without cgroup v2's files. {@code done} last: without it the
   * look failed.
   */
  static final String SHRINK =
      SCAN
          + """
      p=$1; cg=$2
      for m in "$p"*/cancelled; do
        d=${m%/cancelled}
        [ -f "$m" ] && [ ! -f "$d/gone" ] && [ -f "$d/pid" ] || continue
        read -r lead _ < "$d/pid"
        known=' '; plain=' '
        [ -f "$d/procs" ] && read -r known < "$d/procs" && known=" $known "
        scan
        if [ "$known" = ' ' ]; then : > "$d/gone"; continue; fi
        set -- $known
        echo "left ${d#"$p"} $#"
      done
      for m in "$p"*/pid; do
        d=${m%/pid}
        [ -f "$m" ] && [ ! -f "$d/exit" ] && [ ! -f "$d/cancelled" ] || continue
        read -r lead _ < "$m"
        case $lead in ''|*[!0-9]*) continue ;; esac
        [ -d "/proc/$lead" ] || continue
        lim=
        [ -f "$d/limit" ] && read -r lim _ < "$d/limit"
        echo "runs ${d#"$p"} ${lim:--}"
      done
      if [ -r "$cg/memory.current" ] && [ -r "$cg/memory.stat" ]; then
        read -r cur < "$cg/memory.current"
        file=0; unwritten=0; slab=0
        while read -r k v; do
          case $k in
            active_file|inactive_file) file=$((file + v)) ;;
            file_dirty|file_writeback) unwritten=$((unwritten + v)) ;;
            slab_reclaimable) slab=$v ;;
          esac
        done < "$cg/memory.stat"
        [ "$unwritten" -le "$file" ] || unwritten=$file
        need=$((cur - (file - unwritten) - slab))
        [ "$need" -gt 0 ] || need=0
        echo "need $need"
        echo "unwritten $unwritten"
      fi
      echo done
      """;

  /**
   * {@code sh -c LEFTOVERS qits-exec <prefix> <term> <kill>} (qits-4348): end what commands that
   * ended left running. Only a process whose {@link #MARKER} is the directory of a command of this
   * container that has ended, so never one without a marker, and none at all while a command runs
   * or starts, which is looked at before every signal. TERM, up to {@code term} seconds, then
   * KILL and up to {@code kill} seconds. A process is signalled only while its start time is
   * the one noted. One {@code ended <id>} line per process found, then {@code stay <count>} when
   * some outlive the KILL, or {@code busy}.
   */
  static final String LEFTOVERS =
      MARK
          + NAP
          + """
      p=$1; term=$2; settle=$3; rp=') '
      over() {
        if [ -f "$1/exit" ] || [ -f "$1/cancelled" ]; then return 0; fi
        [ -f "$1/pid" ] || return 1
        read -r lead _ < "$1/pid"
        case $lead in ''|*[!0-9]*) return 1 ;; esac
        [ ! -d "/proc/$lead" ]
      }
      left=' '; plain=' '
      find_left() {
        old=$left; left=' '
        for c in "$p"*; do
          [ -d "$c" ] && [ ! -L "$c" ] || continue
          over "$c" || return 1
        done
        for f in /proc/[0-9]*/stat; do
          { read -r l < "$f"; } 2>/dev/null || continue
          q=${f#/proc/}; q=${q%/stat}
          [ "$q" != 1 ] && [ "$q" != "$$" ] || continue
          set -- ${l##*"$rp"}
          case $1 in Z|X) [ "${18:-0}" -gt 1 ] || continue ;; esac
          t=${20}
          case $plain in *" $q:$t "*) continue ;; esac
          case $old in
            *" $q:$t:"*) id=${old#*" $q:$t:"}; left="$left$q:$t:${id%% *} "; continue ;;
          esac
          plain="$plain$q:$t "
          mark "$q"
          case $mark in "$p"*) id=${mark#"$p"} ;; *) continue ;; esac
          case $id in ''|*[!A-Za-z0-9_-]*) continue ;; esac
          [ -d "$mark" ] && [ ! -L "$mark" ] && over "$mark" || continue
          left="$left$q:$t:$id "
          plain=${plain%"$q:$t "}
        done
      }
      send() {
        sig=$1
        for e in $left; do
          q=${e%%:*}; t=${e#*:}; t=${t%%:*}
          { read -r l < "/proc/$q/stat"; } 2>/dev/null || continue
          set -- ${l##*"$rp"}
          [ "${20}" != "$t" ] || kill -s "$sig" "$q" 2>/dev/null
        done
      }
      if ! find_left; then echo busy; echo done; exit 0; fi
      for e in $left; do echo "ended ${e##*:}"; done
      send TERM
      clock; from=$up
      while find_left && [ "$left" != ' ' ] && within "$term"; do nap; done
      clock; from=$up
      while [ "$left" != ' ' ] && within "$settle"; do
        send KILL; nap; find_left || break
      done
      set -- $left
      [ "$#" = 0 ] || echo "stay $#"
      echo done
      """;

  /**
   * {@code sh -c WRITE qits-exec <prefix> <dir> <wait>} (qits-4348): have the filesystem of {@code
   * dir} write its unwritten pages, and wait up to {@code wait} seconds for it. The
   * {@code sync} goes on by itself after that; while one does, another call waits for it rather
   * than start a second.
   */
  static final String WRITE =
      NAP
          + """
      s=$1.sync; dir=$2; wait=$3; rp=') '
      since() {
        t=
        { read -r l < "/proc/$1/stat"; } 2>/dev/null || return 0
        set -- ${l##*"$rp"}
        case $1 in Z|X) ;; *) t=${20} ;; esac
      }
      was=
      [ -f "$s" ] && read -r was < "$s"
      q=${was%%:*}
      since "${q:-0}"
      if [ -z "$t" ] || [ "$q:$t" != "$was" ]; then
        sync -f "$dir" </dev/null >/dev/null 2>&1 &
        q=$!
        since "$q"
        was=$q:$t
        echo "$was" > "$s"
      fi
      clock; from=$up
      while [ -n "$t" ] && [ "$q:$t" = "$was" ] && within "$wait"; do nap; since "$q"; done
      echo done
      """;

  /**
   * {@code sh -c WAIT qits-exec <prefix> <execId>}: waits inside the container until the command
   * reaches a terminal state ({@code exit}, {@code cancelled}, or its pid is gone) and prints one
   * {@link #STATES}-format line so the runner can push {@code exec-exited} immediately instead of
   * waiting for the next poll.
   */
  static final String WAIT =
      """
      p=$1; id=$2; d=$p$id
      [ -d "$d" ] && [ ! -L "$d" ] || exit 0
      i=0
      while [ ! -f "$d/exit" ] && [ ! -f "$d/cancelled" ]; do
        if [ -f "$d/pid" ] && [ ! -L "$d/pid" ]; then
          read -r pid _ < "$d/pid"
          case "$pid" in
            ''|*[!0-9]*) break ;;
            *) [ -d "/proc/$pid" ] || break ;;
          esac
        fi
        if [ "$i" -lt 25 ]; then
          sleep 0.2 2>/dev/null || sleep 1
        else
          sleep 0.5 2>/dev/null || sleep 1
        fi
        i=$((i + 1))
      done
      [ -d "$d" ] && [ ! -L "$d" ] || exit 0
      set -- $(ls -ldn "$d")
      u=$3
      rc=; o1=
      [ -f "$d/exit" ] && [ ! -L "$d/exit" ] && read -r rc o1 _ < "$d/exit"
      case "$rc" in *[!0-9]*) rc= ;; esac
      if [ -n "$rc" ]; then
        o0=0
        [ -f "$d/oom0" ] && [ ! -L "$d/oom0" ] && read -r o0 _ < "$d/oom0"
        echo "$id $u EXITED $rc ${o0:-0} ${o1:-0}"
      elif [ -f "$d/cancelled" ]; then
        echo "$id $u CANCELLED"
      else
        echo "$id $u FAILED"
      fi
      """;

  /** How the commands of one lease are run: as whom, and with which stdin. */
  @FunctionalInterface
  interface StdinRunner {
    RunnerDocker.Result run(List<String> argv, String stdin, Duration deadline);
  }

  private final DockerCommand docker;
  private final TargetNames names;
  private final LeaseContainers containers;
  private final Function<String, Optional<LeaseEntry>> estate;
  private final String base;
  private final Predicate<String> bound;
  private final Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts;
  private final StdinRunner stdinRunner;
  private final BiConsumer<String, ExecReport> onExit;

  /**
   * Each command this runner started, by lease and exec id: the values of its secret variables
   * (empty when it had a secret variable too short to redact). A command missing here that was
   * started with a secret has its log withheld.
   */
  private final Map<String, List<String>> secrets = new ConcurrentHashMap<>();

  /** Active wait processes keyed by {@code leaseId/execId}, stopped on lease end or shutdown. */
  private final Map<String, Process> watchers = new ConcurrentHashMap<>();

  /**
   * Per lease, what keeps a START and a held shrink apart (qits-4348): a START is counted, then
   * holds the read lock until its command runs; a held shrink takes the write lock for its {@code
   * docker update} alone, and only when no START was counted since its look. So no command reads
   * the larger limit just before it goes, and none waits for a look. Also when the lease may be
   * looked at again after a look that timed out.
   */
  private static final class Limit {
    final ReadWriteLock lock = new ReentrantReadWriteLock();
    final AtomicLong starts = new AtomicLong();
    private int timeouts;
    private long notBefore;

    synchronized boolean backedOff() {
      return timeouts > 0 && System.nanoTime() - notBefore < 0;
    }

    synchronized void answered() {
      timeouts = 0;
    }

    /** How long the lease is left alone now. */
    synchronized Duration timedOut() {
      Duration rest = BACKOFF.multipliedBy(1L << Math.min(timeouts, 10));
      rest = rest.compareTo(BACKOFF_MAX) > 0 ? BACKOFF_MAX : rest;
      timeouts++;
      notBefore = System.nanoTime() + rest.toNanos();
      return rest;
    }
  }

  private final Map<String, Limit> limits = new ConcurrentHashMap<>();

  private volatile boolean closed;

  /** The prefix of the commands' secret directories (qits-3510); {@link #SHM} but in a suite. */
  private volatile String shm = SHM;

  /** Where {@link #START} and {@link #SHRINK} read the container's memory; {@link #CGROUP} but in a suite. */
  private volatile String cgroup = CGROUP;

  /** What {@link #write} syncs instead of the lease's work directory: a suite's. */
  private volatile String work;

  /** Why a release command waits for the node mirror now; empty: it may start (qits-3986). */
  private volatile Supplier<Optional<String>> mirrorWaits = Optional::empty;

  /** The shared builder's registry tables now ({@link BuildPlane#registryToml()}); null: none. */
  private volatile Supplier<String> builderRegistries = () -> null;

  /**
   * @param estate the latest estate's entry for a lease id
   * @param bound whether a work key's volume is held, bound into the release work volume, on this
   *     target
   * @param base the prefix of the commands' directories in the container; {@link #BASE} but in a
   *     suite
   */
  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      String base) {
    this(docker, names, containers, estate, bound, route -> Map.of(), base, LeaseExecs::forked, null);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts,
      String base) {
    this(docker, names, containers, estate, bound, nodeArtifacts, base, LeaseExecs::forked, null);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts,
      String base,
      BiConsumer<String, ExecReport> onExit) {
    this(docker, names, containers, estate, bound, nodeArtifacts, base, LeaseExecs::forked, onExit);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      String base,
      StdinRunner stdinRunner) {
    this(docker, names, containers, estate, bound, route -> Map.of(), base, stdinRunner, null);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts,
      String base,
      StdinRunner stdinRunner) {
    this(docker, names, containers, estate, bound, nodeArtifacts, base, stdinRunner, null);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Predicate<String> bound,
      Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts,
      String base,
      StdinRunner stdinRunner,
      BiConsumer<String, ExecReport> onExit) {
    this.docker = docker;
    this.names = names;
    this.containers = containers;
    this.estate = estate;
    this.base = base;
    this.bound = bound;
    this.nodeArtifacts = nodeArtifacts;
    this.stdinRunner = stdinRunner;
    this.onExit = onExit;
  }

  /** These commands with their secret directories under {@code prefix}: a suite's. */
  LeaseExecs shm(String prefix) {
    this.shm = prefix;
    return this;
  }

  /** These commands reading the container's memory under {@code dir}: a suite's. */
  LeaseExecs cgroup(String dir) {
    this.cgroup = dir;
    return this;
  }

  /** These commands syncing {@code dir} as the lease's work directory: a suite's. */
  LeaseExecs work(String dir) {
    this.work = dir;
    return this;
  }

  /**
   * These commands with the node mirror's live state (qits-3986): {@code waits} says why a command
   * of a RELEASE lease that reads through the node mirror must not start now, and {@code
   * registries} is the shared builder's registry tables, which each command of a lease with its
   * own image builder gets afresh.
   */
  LeaseExecs nodeMirror(Supplier<Optional<String>> waits, Supplier<String> registries) {
    this.mirrorWaits = waits;
    this.builderRegistries = registries;
    return this;
  }

  /** The docker CLI forked with {@code stdin} fed to it: the only way a value reaches a START. */
  static RunnerDocker.Result forked(List<String> argv, String stdin, Duration deadline) {
    ContainerProcess.Separated ran =
        ContainerProcess.runSeparate(argv, null, stdin, deadline, ContainerProcess.STDOUT_CAP);
    if (ran.timedOut()) {
      return new RunnerDocker.Result(
          -1, ran.stdout(), "docker exec did not answer within " + deadline.toSeconds() + "s", true,
          ran.stdoutTruncated());
    }
    return new RunnerDocker.Result(
        ran.exitCode(), ran.stdout(), ran.stderrTail(), false, ran.stdoutTruncated());
  }

  /** The one answer to {@code request}; never throws. */
  ExecResult answer(Exec request) {
    try {
      Optional<ExecResult> refused = refusal(request);
      if (refused.isPresent()) {
        return refused.get();
      }
      LeaseEntry entry = estate.apply(request.leaseId()).orElseThrow();
      String container = names.container(request.leaseId());
      Optional<LeaseContainers.Seen> seen = containers.inspect(container);
      if (seen.isEmpty() || !seen.get().running()) {
        return ExecResult.of(
            request.requestId(),
            DockerStatus.NOT_FOUND,
            "lease " + request.leaseId() + " has no running container on this target");
      }
      return switch (request.op()) {
        case START -> start(request, entry, container);
        case STATES -> states(request, container);
        case LOG_PAGE -> page(request, entry, container);
        case CANCEL -> cancel(request, container);
      };
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner's exec %s in lease %s failed: %s", request.op(), request.leaseId(), e);
      return ExecResult.of(
          request.requestId(), DockerStatus.FAILED, "exec " + request.op() + " failed: " + e);
    }
  }

  /** Why the frame is not answered: an id, a lease or a key it may not name. */
  private Optional<ExecResult> refusal(Exec request) {
    if (request.execId() != null && !EXEC_ID.matcher(request.execId()).matches()) {
      return refused(request, "not an exec id: " + request.execId());
    }
    for (String id : request.execIds()) {
      if (id == null || !EXEC_ID.matcher(id).matches()) {
        return refused(request, "not an exec id: " + id);
      }
    }
    Optional<LeaseEntry> entry = estate.apply(request.leaseId());
    if (entry.isEmpty()
        || entry.get().desired() != DesiredState.RUNNING
        || entry.get().slotType() != SlotType.RELEASE) {
      return Optional.of(
          ExecResult.of(
              request.requestId(),
              DockerStatus.NOT_FOUND,
              "no running RELEASE lease " + request.leaseId() + " on this target"));
    }
    if (request.op() == ExecOp.START && entry.get().preparer() && request.workKey() != null) {
      if (!WORK_KEY.matcher(request.workKey()).matches()) {
        return refused(request, "not a release work key: " + request.workKey());
      }
      if (!bound.test(request.workKey())) {
        return refused(
            request, "the work volume of " + request.workKey() + " is not held on this target");
      }
    }
    for (String key : request.env().keySet()) {
      if (!ENV_KEY.matcher(key).matches()) {
        return refused(request, "not an environment key: " + key);
      }
    }
    if (request.op() == ExecOp.START
        && SlotPolicy.of(entry.get()).nodeArtifacts == SlotPolicy.NodeArtifacts.LEASE_NETWORK) {
      // qits-3986: never the platform's URLs while the node's mirror is on but not routed yet
      Optional<String> waits = mirrorWaits.get();
      if (waits != null && waits.isPresent()) {
        return refused(request, waits.get());
      }
    }
    if (request.workdir() != null && !request.workdir().startsWith("/")) {
      return refused(request, "the workdir is not absolute: " + request.workdir());
    }
    if (request.argv() != null
        && request.argv().stream().anyMatch(a -> a == null || a.indexOf('\0') >= 0)) {
      return refused(request, "the command holds a null or a NUL");
    }
    if (request.env().values().stream().anyMatch(v -> v == null || v.indexOf('\0') >= 0)) {
      return refused(request, "an environment value is null or holds a NUL");
    }
    if (request.op() == ExecOp.START && request.secretFiles()) {
      for (String key : request.env().keySet()) {
        if (SecretKeys.isSecret(key) && request.env().containsKey(key + FILE_SUFFIX)) {
          return refused(
              request,
              "the environment names both "
                  + key
                  + " and "
                  + key
                  + FILE_SUFFIX
                  + ", which its secret file would take");
        }
      }
    }
    return Optional.empty();
  }

  private ExecResult start(Exec request, LeaseEntry entry, String container) {
    String workdir = request.workdir() != null ? request.workdir() : workdirOf(request, entry);
    List<String> command =
        List.of(
            "sh", "-c", START, "qits-exec", INNER, dir(request.execId()),
            secretsDir(request.execId()), cgroup);
    ExecEnv execEnv = envOf(request, entry);
    Limit limits = limitOf(request.leaseId());
    limits.starts.incrementAndGet();
    Lock limit = limits.lock.readLock();
    RunnerDocker.Result ran;
    boolean locked;
    try {
      locked = limit.tryLock(START_WAIT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException stopping) {
      Thread.currentThread().interrupt();
      return failed(request, "the runner is stopping");
    }
    if (!locked) {
      LOG.warnf(
          "system-runner starts exec %s in lease %s while its memory limit is still being set",
          request.execId(), request.leaseId());
    }
    try {
      ran =
          stdinRunner.run(
              execArgv(container, true, command),
              stdinOf(
                  execEnv.env(), execEnv.unset(), workdir, request.argv(), request.secretFiles()),
              docker.deadline());
    } finally {
      if (locked) {
        limit.unlock();
      }
    }
    if (ran.exitCode() == 71) {
      return refused(request, "exec " + request.execId() + " exists already").orElseThrow();
    }
    if (ran.exitCode() == NO_TMPFS) {
      return refused(
              request,
              "exec "
                  + request.execId()
                  + " was not started: the lease's /dev/shm is not a tmpfs, so its secret files"
                  + " would reach a disk ("
                  + LeaseLauncher.brief(ran.detail())
                  + ")")
          .orElseThrow();
    }
    if (!ran.ok()) {
      return failed(request, "the command did not start: " + ran.detail());
    }
    if (request.env().keySet().stream().anyMatch(SecretKeys::isSecret)) {
      secrets.put(key(request), secretsOf(request.env()));
    }
    LOG.infof(
        "system-runner started exec %s in lease %s%s",
        request.execId(),
        request.leaseId(),
        request.workKey() == null ? "" : " for " + request.workKey());
    watch(request.leaseId(), request.execId(), container);
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        "",
        null,
        false,
        List.of(new ExecReport(request.execId(), ExecState.RUNNING, null, null, null)));
  }

  /**
   * Watches a started command in its container off the docker pool and reports its terminal state
   * to {@link #onExit}. Best-effort: if the runner restarts or the socket drops, the periodic
   * {@code STATES} poll settles the command as before.
   */
  private void watch(String leaseId, String execId, String container) {
    BiConsumer<String, ExecReport> listener = onExit;
    if (listener == null || closed) {
      return;
    }
    String key = leaseId + "/" + execId;
    List<String> argv =
        execArgv(container, false, List.of("sh", "-c", WAIT, "qits-exec", base, execId));
    Thread.ofVirtual()
        .name("system-runner-exec-watch-" + execId)
        .start(
            () -> {
              Process process = null;
              try {
                if (closed) {
                  return;
                }
                ProcessBuilder pb = new ProcessBuilder(argv);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                process = pb.start();
                Process prior = watchers.put(key, process);
                if (prior != null) {
                  prior.destroyForcibly();
                }
                if (closed) {
                  process.destroyForcibly();
                  return;
                }
                String stdout;
                try (var in = process.getInputStream()) {
                  stdout = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                int rc = process.waitFor();
                if (closed || rc != 0) {
                  return;
                }
                for (Line line : parseLines(stdout)) {
                  ExecReport report = line.report();
                  if (execId.equals(report.execId()) && report.state() != ExecState.RUNNING) {
                    listener.accept(leaseId, report);
                    return;
                  }
                }
              } catch (IOException | InterruptedException | RuntimeException e) {
                if (e instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                LOG.debugf(
                    "system-runner exec watch for %s in lease %s ended: %s",
                    execId, leaseId, e.getMessage());
              } finally {
                if (process != null) {
                  watchers.remove(key, process);
                  if (process.isAlive()) {
                    process.destroyForcibly();
                  }
                }
              }
            });
  }

  /**
   * Where a command runs when its frame names no workdir: {@code /workspace} in a request's lease;
   * in the preparer {@code /work/<work key>}, or {@code /tmp} for no request.
   */
  static String workdirOf(Exec request, LeaseEntry entry) {
    if (!entry.preparer()) {
      // qits-3601: the path the preparer made the request's worktrees at, where git finds them
      return SlotPolicy.workAlias(entry.workVolume()).orElse(SlotPolicy.WORKSPACE_TARGET);
    }
    return request.workKey() == null
        ? "/tmp"
        : SystemRunnerProtocol.PREPARER_WORK_DIR + "/" + request.workKey();
  }

  private ExecResult states(Exec request, String container) {
    return states(request, container, request.execIds());
  }

  private ExecResult states(Exec request, String container, List<String> ids) {
    List<Line> lines;
    try {
      lines = statesOf(request.leaseId(), container, ids);
    } catch (IllegalStateException unread) {
      return failed(request, unread.getMessage());
    }
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        "",
        null,
        false,
        lines.stream().map(Line::report).toList());
  }

  /** One line of {@link #STATES}: a command's report and its user. */
  record Line(ExecReport report, String uid) {}

  /**
   * {@link #STATES} of {@code ids}, read as the container's user; throws, naming docker's answer,
   * when not. A line for an id not asked for, and a second line for one, are dropped.
   */
  private List<Line> statesOf(String leaseId, String container, List<String> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    List<String> command = new ArrayList<>(List.of("sh", "-c", STATES, "qits-exec", base));
    command.addAll(ids);
    RunnerDocker.Result ran = docker.run(execArgv(container, false, command), docker.deadline());
    if (!ran.ok()) {
      throw new IllegalStateException("the states were not read: " + ran.detail());
    }
    Set<String> asked = Set.copyOf(ids);
    Map<String, Line> seen = new java.util.TreeMap<>();
    for (Line line : parseLines(ran.stdout())) {
      String id = line.report().execId();
      if (!asked.contains(id) || seen.containsKey(id)) {
        continue;
      }
      seen.put(id, line);
    }
    return List.copyOf(seen.values());
  }

  /** {@link #STATES}' reports alone. */
  static List<ExecReport> parseStates(String output) {
    return parseLines(output).stream().map(Line::report).toList();
  }

  /** {@link #STATES}' lines; a line it cannot read is skipped. */
  static List<Line> parseLines(String output) {
    List<Line> lines = new ArrayList<>();
    for (String text : (output == null ? "" : output).split("\n")) {
      String[] f = text.strip().split("\\s+");
      if (f.length < 3 || !EXEC_ID.matcher(f[0]).matches() || number(f[1]) == null) {
        continue;
      }
      ExecReport report =
          switch (f[2]) {
            case "RUNNING" -> new ExecReport(f[0], ExecState.RUNNING, null, null, null);
            case "CANCELLED" -> new ExecReport(f[0], ExecState.CANCELLED, null, null, "cancelled");
            case "FAILED" ->
                new ExecReport(
                    f[0], ExecState.FAILED, null, null, "its shell ended without an exit code");
            case "EXITED" -> {
              Integer rc = f.length > 3 ? number(f[3]) : null;
              Long before = f.length > 4 ? longNumber(f[4]) : null;
              Long after = f.length > 5 ? longNumber(f[5]) : null;
              boolean oom =
                  rc != null && rc == 137 && before != null && after != null && after > before;
              yield new ExecReport(
                  f[0],
                  ExecState.EXITED,
                  rc,
                  oom,
                  oom ? "the kernel's OOM killer ended it: the lease's memory was too small" : null);
            }
            default -> null;
          };
      if (report != null) {
        lines.add(new Line(report, f[1]));
      }
    }
    lines.sort(Comparator.comparing(l -> l.report().execId()));
    return lines;
  }

  private ExecResult page(Exec request, LeaseEntry entry, String container) {
    List<String> own = secrets.get(key(request));
    if (own == null && !Boolean.FALSE.equals(request.secretEnv())) {
      return refused(
              request,
              "the log of exec "
                  + request.execId()
                  + " is withheld: it was started with a secret this runner no longer holds"
                  + " (it restarted), so it cannot be redacted")
          .orElseThrow();
    }
    List<byte[]> hide = new ArrayList<>();
    for (String secret : secretsOf(entry.spec().env())) {
      hide.add(secret.getBytes(StandardCharsets.UTF_8));
    }
    for (String secret : own == null ? List.<String>of() : own) {
      hide.add(secret.getBytes(StandardCharsets.UTF_8));
    }
    int reach = hide.stream().mapToInt(s -> s.length - 1).max().orElse(0);
    long offset = request.offset() == null ? 0 : request.offset();
    long from = Math.max(0, offset - reach);
    long count = (offset - from) + PAGE_BYTES + reach;
    RunnerDocker.Result ran =
        docker.run(
            execArgv(
                container,
                false,
                List.of(
                    "sh",
                    "-c",
                    PAGE,
                    "qits-exec",
                    dir(request.execId()),
                    Long.toString(from),
                    Long.toString(count))),
            docker.deadline());
    if (ran.exitCode() == 3) {
      return noSuchExec(request);
    }
    if (!ran.ok()) {
      return failed(request, "the log was not read: " + ran.detail());
    }
    String out = ran.stdout();
    int newline = out.indexOf('\n');
    long size;
    byte[] window;
    try {
      size = Long.parseLong(out.substring(0, Math.max(newline, 0)).strip());
      window = Base64.getMimeDecoder().decode(out.substring(newline + 1).strip());
    } catch (IllegalArgumentException unreadable) {
      return failed(request, "the log page was not readable");
    }
    Page page = cut(window, (int) Math.min(offset - from, window.length), from, size, hide);
    return new ExecResult(
        request.requestId(), DockerStatus.OK, null, page.text(), page.next(), page.more(), List.of());
  }

  /** One page of a log: its redacted text, the offset after it, and whether more follows. */
  record Page(String text, long next, boolean more) {}

  /**
   * The page of {@code window} — the log's bytes from {@code from}, of {@code size} in all — that
   * starts {@code start} bytes in: at most {@link #PAGE_BYTES}, ending after its last whole line
   * when more follows (else after its last whole character), never inside a secret, and with every
   * secret in {@code hide} found anywhere in the window replaced by {@link #REDACTED}, one that
   * began before the page or ends after it included.
   */
  static Page cut(byte[] window, int start, long from, long size, List<byte[]> hide) {
    boolean[] masked = new boolean[window.length];
    for (byte[] secret : hide) {
      if (secret.length == 0) {
        continue;
      }
      for (int i = 0; i + secret.length <= window.length; i++) {
        if (matches(window, i, secret)) {
          for (int j = i; j < i + secret.length; j++) {
            masked[j] = true;
          }
        }
      }
    }
    int max = Math.min(window.length, start + PAGE_BYTES);
    boolean more = from + max < size;
    int end = max;
    if (more) {
      int line = -1;
      for (int i = max - 1; i >= start; i--) {
        if (window[i] == '\n') {
          line = i;
          break;
        }
      }
      if (line >= 0) {
        end = line + 1;
      } else {
        while (end > start && end < window.length && (window[end] & 0xC0) == 0x80) {
          end--;
        }
        if (end == start) {
          end = max;
        }
      }
    }
    while (end > start && end < window.length && masked[end - 1] && masked[end]) {
      end++;
    }
    StringBuilder text = new StringBuilder();
    ByteArrayOutputStream plain = new ByteArrayOutputStream();
    boolean inSecret = false;
    for (int i = start; i < end; i++) {
      if (masked[i]) {
        if (!inSecret) {
          text.append(plain.toString(StandardCharsets.UTF_8));
          plain.reset();
          text.append(REDACTED);
          inSecret = true;
        }
      } else {
        inSecret = false;
        plain.write(window[i]);
      }
    }
    text.append(plain.toString(StandardCharsets.UTF_8));
    long next = from + end;
    return new Page(text.toString(), next, next < size);
  }

  private static boolean matches(byte[] window, int at, byte[] secret) {
    for (int k = 0; k < secret.length; k++) {
      if (window[at + k] != secret[k]) {
        return false;
      }
    }
    return true;
  }

  private ExecResult cancel(Exec request, String container) {
    RunnerDocker.Result ran =
        docker.run(
            execArgv(
                container,
                false,
                List.of(
                    "sh",
                    "-c",
                    CANCEL,
                    "qits-exec",
                    dir(request.execId()),
                    Integer.toString(CANCEL_GRACE_SECONDS),
                    secretsDir(request.execId()),
                    Integer.toString(CANCEL_SETTLE_SECONDS))),
            docker.deadline().plusSeconds(CANCEL_GRACE_SECONDS + CANCEL_SETTLE_SECONDS));
    if (ran.exitCode() == 3) {
      return noSuchExec(request);
    }
    if (!ran.ok()) {
      return failed(request, "the command was not cancelled: " + ran.detail());
    }
    LOG.infof("system-runner cancelled exec %s in lease %s", request.execId(), request.leaseId());
    String said = ran.stdout() == null ? "" : ran.stdout().strip();
    if (said.startsWith("left ")) {
      LOG.warnf(
          "system-runner cancelled exec %s in lease %s, but %s of its processes outlived the kill:"
              + " the lease keeps its memory until they are gone",
          request.execId(), request.leaseId(), said.substring("left ".length()));
    }
    ExecResult states = states(request, container, List.of(request.execId()));
    return new ExecResult(
        request.requestId(), states.status(), states.detail(), "", null, false, states.execs());
  }

  private Limit limitOf(String leaseId) {
    return limits.computeIfAbsent(leaseId, ignored -> new Limit());
  }

  /**
   * What a look before a smaller limit found (qits-4348): why the limit waits, or empty when it may
   * go down; {@code starts} and {@code at} say what it is still good for ({@link #set}).
   */
  record Look(Optional<ShrinkWait> waits, boolean kept, long starts, long at) {}

  /**
   * Whether {@code container}'s memory limit may go down to {@code wanted} bytes now (qits-4348):
   * not while a cancelled command still has processes, nor while the memory in use that the kernel
   * cannot drop, and {@link #SHRINK_MARGIN} above it, is more than that — whoever holds it. The
   * kernel kills processes at once when a limit is set below what it can reclaim. A look that fails
   * is a reason too, and one that timed out keeps the next ones away for a while ({@link
   * #BACKOFF}). Without cgroup v2's files only the processes decide. When the container may have
   * {@code kept} a larger limit, a command that runs and started under more than {@code wanted}, or
   * under a limit nobody noted, is a reason too, named only when there is no other.
   *
   * <p>With {@code clear}, a RELEASE lease held by memory alone is helped along and looked at
   * again: unwritten pages that alone are too many are written ({@link #WRITE}), and with no
   * command running, what ended commands left behind is ended ({@link #LEFTOVERS}). Each docker
   * call has {@link #LOOK_DEADLINE}, so this is never for a caller that holds the node up.
   */
  Look look(String leaseId, String container, long wanted, boolean kept, boolean clear) {
    Limit limit = limitOf(leaseId);
    long starts = limit.starts.get();
    if (limit.backedOff()) {
      return new Look(
          Optional.of(new ShrinkWait("the last look into it timed out", false)),
          kept, starts, System.nanoTime());
    }
    boolean mayClear =
        clear
            && estate.apply(leaseId).filter(e -> e.slotType() == SlotType.RELEASE).isPresent();
    boolean wrote = false;
    boolean ended = false;
    while (true) {
      long at = System.nanoTime();
      Found found = read(limit, leaseId, container);
      Optional<ShrinkWait> waits = found.waits(wanted, kept);
      if (mayClear && waits.isPresent() && found.byMemory(wanted)) {
        if (found.need() - found.unwritten() + SHRINK_MARGIN <= wanted) {
          if (!wrote) {
            wrote = true;
            write(limit, leaseId, container);
            continue;
          }
        } else if (!ended && found.runs().isEmpty()) {
          ended = true;
          if (endLeftovers(limit, starts, leaseId, container)) {
            continue;
          }
        }
      }
      return new Look(waits, kept, starts, at);
    }
  }

  /**
   * {@code set} run when {@code look} still allows it, else why not (qits-4348). When the container
   * may have kept a larger limit, no command may have started since the look, and none starts
   * during the {@code docker update}; one that is starting is waited for by another attempt, never
   * here.
   */
  Optional<ShrinkWait> set(String leaseId, Look look, Runnable set) {
    if (look.waits().isPresent()) {
      return look.waits();
    }
    if (System.nanoTime() - look.at() > LOOK_VALID.toNanos()) {
      return Optional.of(new ShrinkWait("the look into it is too old", true));
    }
    if (!look.kept()) {
      set.run();
      return Optional.empty();
    }
    Limit limit = limitOf(leaseId);
    Lock lock = limit.lock.writeLock();
    if (!lock.tryLock()) {
      return Optional.of(new ShrinkWait("a command starts in it", true));
    }
    try {
      if (limit.starts.get() != look.starts()) {
        return Optional.of(new ShrinkWait("a command started in it", true));
      }
      set.run();
      return Optional.empty();
    } finally {
      lock.unlock();
    }
  }

  /**
   * {@code act} run while no command runs in {@code container} and none starts in it, else why not
   * (qits-4734): by work when a command runs or starts, not so when the look failed. A START that
   * comes meanwhile waits, as for a held shrink.
   */
  Optional<ShrinkWait> whenIdle(String leaseId, String container, Runnable act) {
    Limit limit = limitOf(leaseId);
    long starts = limit.starts.get();
    if (limit.backedOff()) {
      return Optional.of(new ShrinkWait("the last look into it timed out", false));
    }
    Found found = read(limit, leaseId, container);
    if (found.unread() != null) {
      return Optional.of(
          new ShrinkWait("what runs in it could not be read: " + found.unread(), false));
    }
    if (!found.runs().isEmpty()) {
      return Optional.of(
          new ShrinkWait("exec " + found.runs().keySet().iterator().next() + " runs in it", true));
    }
    Lock lock = limit.lock.writeLock();
    if (!lock.tryLock()) {
      return Optional.of(new ShrinkWait("a command starts in it", true));
    }
    try {
      if (limit.starts.get() != starts) {
        return Optional.of(new ShrinkWait("a command started in it", true));
      }
      act.run();
      return Optional.empty();
    } finally {
      lock.unlock();
    }
  }

  /**
   * One {@link #SHRINK} answer.
   *
   * @param unread why it could not be read, else null
   * @param left the first cancelled command with live processes, as {@code <id> <count>}, else null
   * @param runs each command that runs and the limit it started under, null when nobody noted it
   * @param need the bytes the kernel cannot drop, {@code unwritten} those of them that it can once
   *     they are written; 0 without cgroup v2
   */
  private record Found(
      String unread, String left, Map<String, Optional<Long>> runs, long need, long unwritten) {

    boolean byMemory(long wanted) {
      return unread == null && left == null && need > 0 && need + SHRINK_MARGIN > wanted;
    }

    Optional<ShrinkWait> waits(long wanted, boolean kept) {
      if (unread != null) {
        return Optional.of(new ShrinkWait("what runs in it could not be read: " + unread, false));
      }
      if (left != null) {
        String[] f = left.split(" ");
        return Optional.of(
            new ShrinkWait(
                "cancelled exec " + f[0] + " still has " + f[1] + " process(es)", false));
      }
      if (byMemory(wanted)) {
        return Optional.of(new ShrinkWait(need + " bytes in use cannot be reclaimed", false));
      }
      return kept
          ? runs.entrySet().stream()
              .filter(run -> run.getValue().map(under -> under > wanted).orElse(true))
              .findFirst()
              .map(
                  run ->
                      new ShrinkWait(
                          "exec " + run.getKey() + " started under a larger limit", true))
          : Optional.empty();
    }
  }

  private Found read(Limit limit, String leaseId, String container) {
    RunnerDocker.Result ran = script(limit, leaseId, container, SHRINK, base, cgroup);
    List<String> lines = linesOf(ran);
    if (!ran.ok() || !lines.contains("done")) {
      return new Found(LeaseLauncher.brief(ran.detail()), null, Map.of(), 0, 0);
    }
    String left = null;
    Map<String, Optional<Long>> runs = new LinkedHashMap<>();
    long need = 0;
    long unwritten = 0;
    for (String line : lines) {
      String[] f = line.split(" ");
      if (f[0].equals("left") && f.length == 3 && left == null) {
        left = f[1] + " " + f[2];
      } else if (f[0].equals("runs") && f.length == 3) {
        runs.put(f[1], Optional.ofNullable(longNumber(f[2])));
      } else if (f[0].equals("need") && f.length == 2 && longNumber(f[1]) != null) {
        need = longNumber(f[1]);
      } else if (f[0].equals("unwritten") && f.length == 2 && longNumber(f[1]) != null) {
        unwritten = longNumber(f[1]);
      }
    }
    return new Found(null, left, runs, need, unwritten);
  }

  /** The work directory's filesystem writes its pages, for up to 4 s ({@link #WRITE}). */
  private void write(Limit limit, String leaseId, String container) {
    String where =
        work != null
            ? work
            : estate.apply(leaseId).filter(LeaseEntry::preparer).isPresent()
                ? SystemRunnerProtocol.PREPARER_WORK_DIR
                : SlotPolicy.WORKSPACE_TARGET;
    script(limit, leaseId, container, WRITE, base, where, "4");
  }

  /**
   * Ends what ended commands left behind ({@link #LEFTOVERS}: 2 s after TERM, 1 s after KILL), and
   * says whether there was any. Not when a command starts or started since {@code starts}.
   */
  private boolean endLeftovers(Limit limit, long starts, String leaseId, String container) {
    Lock lock = limit.lock.writeLock();
    if (!lock.tryLock()) {
      return false;
    }
    List<String> lines;
    try {
      if (limit.starts.get() != starts) {
        return false;
      }
      lines = linesOf(script(limit, leaseId, container, LEFTOVERS, base, "2", "1"));
    } finally {
      lock.unlock();
    }
    Map<String, Integer> ended = new LinkedHashMap<>();
    for (String line : lines) {
      if (line.startsWith("ended ")) {
        ended.merge(line.substring("ended ".length()), 1, Integer::sum);
      } else if (line.startsWith("stay ")) {
        LOG.warnf(
            "system-runner could not end %s process(es) left behind in lease %s",
            line.substring("stay ".length()), leaseId);
      }
    }
    ended.forEach(
        (exec, count) ->
            LOG.infof(
                "system-runner ended %d process(es) that exec %s left behind in lease %s: they kept"
                    + " its memory from going down",
                count, exec, leaseId));
    return !ended.isEmpty();
  }

  /** One of the shrink's scripts, under {@link #LOOK_DEADLINE}; a timeout backs the lease off. */
  private RunnerDocker.Result script(
      Limit limit, String leaseId, String container, String script, String... args) {
    List<String> command = new ArrayList<>(List.of("sh", "-c", script, "qits-exec"));
    command.addAll(List.of(args));
    RunnerDocker.Result ran = docker.run(execArgv(container, false, command), LOOK_DEADLINE);
    if (ran.timedOut()) {
      LOG.warnf(
          "system-runner's look into lease %s did not answer within %ds; the next one is in %ds",
          leaseId, LOOK_DEADLINE.toSeconds(), limit.timedOut().toSeconds());
    } else {
      limit.answered();
    }
    return ran;
  }

  private static List<String> linesOf(RunnerDocker.Result ran) {
    return ran.stdout() == null ? List.of() : ran.stdout().lines().map(String::strip).toList();
  }

  /**
   * {@code docker exec [-i] <container> <command…>}: {@code -i} only for a START, whose environment
   * comes on stdin; no {@code -t}, and no value of the environment.
   */
  private List<String> execArgv(String container, boolean stdin, List<String> command) {
    List<String> argv = new ArrayList<>(List.of(docker.binary(), "exec"));
    if (stdin) {
      argv.add("-i");
    }
    argv.add(container);
    argv.addAll(command);
    return argv;
  }

  /** The environment to export and the container variables to unset before starting a command. */
  record ExecEnv(Map<String, String> env, List<String> unset) {}

  /**
   * The environment a START feeds to the command: {@code request.env()} with the node mirror's
   * live artifacts and git addresses in place of any registry variable declared by the lease's spec
   * or the command (qits-3545). A standing preparer or request container can start before the node
   * mirror is routed or outlive a mirror restart, so reading the mirror at each exec keeps every
   * command on the live mirror without recreating the container. Like {@link
   * SlotPolicy#containerSpec}, a caller's own {@link NodeMirrorPlane#NODE_GOPROXY} or {@link
   * NodeMirrorPlane#NODE_GIT_URL} is dropped: only the runner sets them, and either is unset when
   * the mirror is not currently routed.
   */
  ExecEnv envOf(Exec request, LeaseEntry entry) {
    SlotPolicy policy = SlotPolicy.of(entry);
    if (!policy.nodeArtifacts.inEnvironment()) {
      return new ExecEnv(request.env(), List.of());
    }
    Map<String, String> node = nodeArtifacts.apply(policy.nodeArtifacts);
    Map<String, String> specEnv =
        entry.spec() != null && entry.spec().env() != null ? entry.spec().env() : Map.of();
    Map<String, String> env = new LinkedHashMap<>();
    request
        .env()
        .forEach(
            (key, value) -> {
              if (NodeMirrorPlane.NODE_GOPROXY.equals(key)
                  || NodeMirrorPlane.NODE_GIT_URL.equals(key)) {
                return;
              }
              env.put(key, value);
            });
    for (String key : NodeMirrorPlane.ARTIFACTS_VARIABLES) {
      if (specEnv.containsKey(key) || env.containsKey(key)) {
        if (node.containsKey(key)) {
          env.put(key, node.get(key));
        } else if (!env.containsKey(key) && specEnv.containsKey(key)) {
          env.put(key, specEnv.get(key));
        }
      }
    }
    List<String> unset = new ArrayList<>();
    if ((specEnv.containsKey("GOPROXY") || env.containsKey("GOPROXY"))
        && node.containsKey("GOPROXY")) {
      env.put(NodeMirrorPlane.NODE_GOPROXY, node.get("GOPROXY"));
    } else {
      unset.add(NodeMirrorPlane.NODE_GOPROXY);
    }
    if (node.containsKey(NodeMirrorPlane.NODE_GIT_URL)) {
      env.put(NodeMirrorPlane.NODE_GIT_URL, node.get(NodeMirrorPlane.NODE_GIT_URL));
    } else {
      unset.add(NodeMirrorPlane.NODE_GIT_URL);
    }
    if (policy.imageBuilder(entry.spec())) {
      // qits-3986: the tables of now, not of the container's create, which may predate the cache
      env.remove(SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG);
      String tables = builderRegistries.get();
      if (tables != null && !tables.isEmpty()) {
        env.put(
            SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG,
            Base64.getEncoder().encodeToString(tables.getBytes(StandardCharsets.UTF_8)));
      }
    }
    return new ExecEnv(env, unset);
  }

  /**
   * What START reads on stdin, one line each, every value as base64 of its UTF-8 bytes: {@code @w
   * <workdir>}, {@code @a <argument>} per argument in order, {@code @u <key>} per variable to
   * unset, and {@code KEY=<value>} per variable (a key never starts with {@code @}). The lines are
   * plain ASCII, so the bytes reach the container whole whatever the runner's locale or default
   * charset.
   */
  static String stdinOf(Map<String, String> env, String workdir, List<String> argv) {
    return stdinOf(env, List.of(), workdir, argv);
  }

  static String stdinOf(
      Map<String, String> env, List<String> unset, String workdir, List<String> argv) {
    return stdinOf(env, unset, workdir, argv, false);
  }

  /**
   * {@link #stdinOf(Map, List, String, List)}, with each variable {@link SecretKeys} names secret
   * as an {@code @s KEY=<value>} line when {@code secretFiles} (qits-3510): START writes it to a
   * file rather than export it.
   */
  static String stdinOf(
      Map<String, String> env,
      List<String> unset,
      String workdir,
      List<String> argv,
      boolean secretFiles) {
    StringBuilder lines = new StringBuilder();
    lines.append("@w ").append(base64(workdir)).append('\n');
    argv.forEach(arg -> lines.append("@a ").append(base64(arg)).append('\n'));
    unset.forEach(key -> lines.append("@u ").append(key).append('\n'));
    env.forEach(
        (key, value) -> {
          if (secretFiles && SecretKeys.isSecret(key)) {
            lines.append("@s ");
          }
          lines.append(key).append('=').append(base64(value)).append('\n');
        });
    return lines.toString();
  }

  private static String base64(String value) {
    return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  /** The values of {@code env}'s secret variables that are long enough to redact. */
  static List<String> secretsOf(Map<String, String> env) {
    List<String> values = new ArrayList<>();
    env.forEach(
        (key, value) -> {
          if (value != null
              && value.length() >= DockerOperations.MIN_SECRET
              && SecretKeys.isSecret(key)) {
            values.add(value);
          }
        });
    return values;
  }

  /**
   * Keep what is known of the commands of the leases in {@code running} alone: a command's log is
   * redacted as long as its lease runs, and its secrets are forgotten when the lease ends.
   */
  void retain(Set<String> running) {
    secrets.keySet().removeIf(k -> !running.contains(k.substring(0, k.indexOf('/'))));
    limits.keySet().retainAll(running);
    watchers
        .entrySet()
        .removeIf(
            entry -> {
              if (!running.contains(entry.getKey().substring(0, entry.getKey().indexOf('/')))) {
                entry.getValue().destroyForcibly();
                return true;
              }
              return false;
            });
  }

  /** Whether {@code pid} is a watcher's docker call, open for as long as its command runs. */
  boolean watches(long pid) {
    return watchers.values().stream().anyMatch(process -> process.pid() == pid);
  }

  /** Stop every in-flight exec watcher; called on runner shutdown/rollover. */
  void close() {
    closed = true;
    watchers.forEach((k, p) -> p.destroyForcibly());
    watchers.clear();
  }

  /** How many commands' secrets are held, for a suite. */
  int held() {
    return secrets.size();
  }

  private String dir(String execId) {
    return base + execId;
  }

  /** The directory of a command's secret files (qits-3510), whether it has any or not. */
  private String secretsDir(String execId) {
    return shm + execId;
  }

  /** What a secret's variable becomes when it is a file (qits-3510): {@code <KEY>_FILE}. */
  static final String FILE_SUFFIX = "_FILE";

  private static String key(Exec request) {
    return request.leaseId() + "/" + request.execId();
  }

  /**
   * No directory of the command in the lease's container. qits-system reads the {@code "no exec "}
   * prefix of its detail as a log that is gone (EXEC_LOG_GONE, qits-3969), its other NOT_FOUND
   * answers as a lease this runner does not hold running now: keep it.
   */
  private ExecResult noSuchExec(Exec request) {
    return ExecResult.of(
        request.requestId(),
        DockerStatus.NOT_FOUND,
        "no exec " + request.execId() + " in lease " + request.leaseId());
  }

  private static Optional<ExecResult> refused(Exec request, String why) {
    return Optional.of(ExecResult.of(request.requestId(), DockerStatus.REFUSED, why));
  }

  private static ExecResult failed(Exec request, String why) {
    return ExecResult.of(request.requestId(), DockerStatus.FAILED, LeaseLauncher.brief(why));
  }

  private static Integer number(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Long longNumber(String s) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
