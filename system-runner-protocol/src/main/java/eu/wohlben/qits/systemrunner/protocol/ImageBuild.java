package eu.wohlben.qits.systemrunner.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What a platform-owned {@link SlotType#IMAGE_BUILD} lease builds (qits-3379).
 *
 * <p><b>No repository script.</b> Unlike {@link SlotType#RELEASE}, an image build lease never runs
 * a shell script supplied in {@code spec.env}. The runner executes a fixed platform wrapper that
 * invokes {@code buildctl} against the target's {@code BuildPlane} using these validated fields,
 * passing node-mirror artifact URLs as build args and keeping any push credential strictly inside
 * BuildKit's client auth session — never as a {@code --secret} readable by {@code RUN} lines.
 *
 * @param worktree relative path inside the request work volume (e.g. {@code worktrees/fold}), or
 *     null for the work volume root
 * @param context relative build context directory inside {@code worktree}, or null for {@code .}
 * @param dockerfileDir relative directory holding {@code dockerfile} inside {@code worktree}, or
 *     null to auto-detect ({@code .} if {@code Dockerfile} exists there, else {@code docker})
 * @param dockerfile Dockerfile filename inside {@code dockerfileDir}, or null for {@code
 *     Dockerfile}
 * @param target optional BuildKit {@code --opt target=...} stage name, or null
 * @param image optional image reference to push (e.g. {@code registry.qits.wohlben.eu/qits/x:1}),
 *     required when {@code push} is true
 * @param push whether to push {@code image}
 * @param outputDir optional relative directory under {@code worktree} for {@code --output
 *     type=local,dest=...} (e.g. {@code .sbom} or {@code out}), or null
 * @param buildArgs optional validated build arguments passed via {@code --opt build-arg:K=V}
 * @param tags optional further full image references pushed by the same build as {@code image}
 *     (qits-3883); each validated like {@code image}, and non-empty requires {@code push}
 * @param cacheFrom optional image reference imported as a registry layer cache; an unresolvable
 *     reference is a BuildKit warning, not a failure (qits-3883)
 * @param cacheInline whether to export the layer cache inline into the pushed image (qits-3883)
 */
public record ImageBuild(
    String worktree,
    String context,
    String dockerfileDir,
    String dockerfile,
    String target,
    String image,
    boolean push,
    String outputDir,
    Map<String, String> buildArgs,
    List<String> tags,
    String cacheFrom,
    boolean cacheInline) {

  /** The pre-qits-3883 shape: no extra tags, no cache import, no inline cache export. */
  public ImageBuild(
      String worktree,
      String context,
      String dockerfileDir,
      String dockerfile,
      String target,
      String image,
      boolean push,
      String outputDir,
      Map<String, String> buildArgs) {
    this(
        worktree,
        context,
        dockerfileDir,
        dockerfile,
        target,
        image,
        push,
        outputDir,
        buildArgs,
        List.of(),
        null,
        false);
  }

  private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z0-9._/@+-]+");
  private static final Pattern SAFE_FILE = Pattern.compile("[A-Za-z0-9._+-]+");
  private static final Pattern SAFE_TARGET = Pattern.compile("[A-Za-z0-9._-]+");
  private static final Pattern SAFE_IMAGE = Pattern.compile("[A-Za-z0-9._:/@+-]+");
  private static final Pattern SAFE_ARG_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  public ImageBuild {
    worktree = normalizePath("worktree", worktree);
    context = normalizePath("context", context);
    dockerfileDir = normalizePath("dockerfileDir", dockerfileDir);
    dockerfile = normalizeFile("dockerfile", dockerfile);
    target = normalizePattern("target", target, SAFE_TARGET);
    image = normalizePattern("image", image, SAFE_IMAGE);
    outputDir = normalizePath("outputDir", outputDir);
    if (push && image == null) {
      throw new IllegalArgumentException("imageBuild.image is required when push is true");
    }
    if (push && outputDir != null) {
      throw new IllegalArgumentException("imageBuild cannot both push and export outputDir");
    }
    cacheFrom = normalizePattern("cacheFrom", cacheFrom, SAFE_IMAGE);
    if (tags == null || tags.isEmpty()) {
      tags = List.of();
    } else {
      List<String> checked = new ArrayList<>();
      for (String t : tags) {
        String v = normalizePattern("tags", t, SAFE_IMAGE);
        if (v == null) {
          throw new IllegalArgumentException("imageBuild.tags entries must not be blank");
        }
        checked.add(v);
      }
      tags = Collections.unmodifiableList(checked);
      if (!push) {
        throw new IllegalArgumentException("imageBuild.tags require push to be true");
      }
    }
    if (buildArgs == null || buildArgs.isEmpty()) {
      buildArgs = Map.of();
    } else {
      Map<String, String> copy = new LinkedHashMap<>();
      for (Map.Entry<String, String> e : buildArgs.entrySet()) {
        String k = e.getKey();
        String v = e.getValue();
        if (k == null || !SAFE_ARG_KEY.matcher(k).matches()) {
          throw new IllegalArgumentException("invalid imageBuild buildArg key: " + k);
        }
        if (v == null || v.indexOf('\0') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
          throw new IllegalArgumentException("invalid imageBuild buildArg value for " + k);
        }
        copy.put(k, v);
      }
      buildArgs = Collections.unmodifiableMap(copy);
    }
  }

  private static String normalizePath(String field, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (v.startsWith("/") || v.contains("..") || !SAFE_PATH.matcher(v).matches()) {
      throw new IllegalArgumentException("imageBuild." + field + " is not a safe relative path: " + v);
    }
    return v;
  }

  private static String normalizeFile(String field, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (v.equals(".") || v.equals("..") || !SAFE_FILE.matcher(v).matches()) {
      throw new IllegalArgumentException("imageBuild." + field + " is not a safe filename: " + v);
    }
    return v;
  }

  private static String normalizePattern(String field, String value, Pattern pattern) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (!pattern.matcher(v).matches()) {
      throw new IllegalArgumentException("imageBuild." + field + " is invalid: " + v);
    }
    return v;
  }
}
