package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The target runner's keys in the host's {@link Ack} — its {@link Ack#extensions()}: {@code
 * slotImages{workspace, desk, agent, release}}, {@code probeImage}, {@code registryMirrors},
 * {@code nodeMirror} (qits-3003) and {@code nodeMirrorResets} (qits-3021). The host writes them with {@link #extensions()}, the runner reads them
 * with {@link #of(Ack)}; one spelling, here.
 *
 * <p>A {@code slotImages.ci} member from a host before qits-4010 is ignored: the CI slot type is
 * removed.
 *
 * <p>{@code nodeMirror} is strictly additive, no capability bump: a runner before it ignores the
 * key, and an {@code Ack} without it (a host before it) reads as null, which the runner takes as
 * off ({@link #nodeMirrorOrOff()}). A host puts it in with the four-argument constructor; the
 * three-argument one leaves it out, spelling the {@code Ack} exactly as before.
 *
 * <p>The artifacts (qits-3004) and image (qits-3005) options extend both objects in place,
 * additively too: {@code nodeMirror.artifacts} with {@code mirrorUrl} and {@code nodeMirror.images}
 * with {@code imageMirrorUrl}, which share {@code registryUrl}, and {@code
 * nodeMirrorResets.artifacts} and {@code .images}; each absent key reads as off, null or 0 ({@link
 * NodeMirror}, {@link NodeMirrorResets}).
 *
 * <p>{@code nodeMirrorResets} is strictly additive the same way: a host puts it in with the
 * five-argument constructor once a reset was ever asked, and an {@code Ack} without it reads as
 * null, which the runner takes as no reset ({@link #nodeMirrorResetsOrNone()}).
 *
 * @param slotImages each slot type's image prefix; never null when decoded ({@link SlotImages#NONE})
 * @param probeImage the pinned workspace image the login probe runs, or null
 * @param registryMirrors {@code from → to} registry mirrors for the build plane; null when the host
 *     sent none, which is not the same as an empty map
 * @param nodeMirror the node mirror the host wants ({@link NodeMirror#OFF} or {@link
 *     NodeMirror#on}); null when the host sent none, which means off
 * <p>{@code builderMemory} (qits-3957) is strictly additive the same way: the MB the target's
 * builder may take, the node's release memory, which qits-system charges each image build from. The
 * runner runs its builder under it and lets in as many builds as it holds. A host leaves it out
 * while the target offers none, and so does every host before it: null, the runner's own builder.
 *
 * @param nodeMirrorResets each node mirror option's reset generation ({@link NodeMirrorResets});
 *     null when the host sent none, which means no reset was ever asked
 * @param builderMemory the builder's budget in MB, positive; null when the host sent none
 */
public record SystemRunnerAck(
    SlotImages slotImages,
    String probeImage,
    Map<String, String> registryMirrors,
    NodeMirror nodeMirror,
    NodeMirrorResets nodeMirrorResets,
    Integer builderMemory) {

  public SystemRunnerAck {
    slotImages = slotImages == null ? SlotImages.NONE : slotImages;
    builderMemory = builderMemory == null || builderMemory <= 0 ? null : builderMemory;
  }

  /** Without a builder budget: the {@code Ack} as a host before qits-3957 spells it. */
  public SystemRunnerAck(
      SlotImages slotImages,
      String probeImage,
      Map<String, String> registryMirrors,
      NodeMirror nodeMirror,
      NodeMirrorResets nodeMirrorResets) {
    this(slotImages, probeImage, registryMirrors, nodeMirror, nodeMirrorResets, null);
  }

  /** Without a node mirror: the {@code Ack} as a host before qits-3003 spells it. */
  public SystemRunnerAck(
      SlotImages slotImages, String probeImage, Map<String, String> registryMirrors) {
    this(slotImages, probeImage, registryMirrors, null, null, null);
  }

  /** Without a reset: the {@code Ack} as a host before qits-3021 spells it. */
  public SystemRunnerAck(
      SlotImages slotImages,
      String probeImage,
      Map<String, String> registryMirrors,
      NodeMirror nodeMirror) {
    this(slotImages, probeImage, registryMirrors, nodeMirror, null, null);
  }

  /** {@link #nodeMirror()}, with "the host sent none" read as {@link NodeMirror#OFF}. */
  public NodeMirror nodeMirrorOrOff() {
    return nodeMirror == null ? NodeMirror.OFF : nodeMirror;
  }

  /** {@link #nodeMirrorResets()}, with "the host sent none" read as {@link NodeMirrorResets#NONE}. */
  public NodeMirrorResets nodeMirrorResetsOrNone() {
    return nodeMirrorResets == null ? NodeMirrorResets.NONE : nodeMirrorResets;
  }

  /** The keys as the host puts them into {@code new Ack(capability, slots, adopted, extensions)}. */
  public Map<String, Object> extensions() {
    Map<String, Object> map = new LinkedHashMap<>();
    Map<String, Object> images = new LinkedHashMap<>();
    images.put(Field.WORKSPACE, slotImages.workspace());
    images.put(Field.DESK, slotImages.desk());
    // strictly additive (qits-2519): absent rather than null when unknown, so an Ack without an
    // agent prefix keeps the spelling every runner before it read
    if (slotImages.agent() != null) {
      images.put(Field.AGENT, slotImages.agent());
    }
    // qits-3372, additive the same way
    if (slotImages.release() != null) {
      images.put(Field.RELEASE, slotImages.release());
    }
    map.put(Field.SLOT_IMAGES, images);
    map.put(Field.PROBE_IMAGE, probeImage);
    map.put(Field.REGISTRY_MIRRORS, registryMirrors == null ? null : new LinkedHashMap<>(registryMirrors));
    // qits-3003, additive: absent rather than null when the host names none
    if (nodeMirror != null) {
      map.put(Field.NODE_MIRROR, nodeMirror.toWire());
    }
    // qits-3021, additive: absent rather than null while the host names none
    if (nodeMirrorResets != null) {
      map.put(Field.NODE_MIRROR_RESETS, nodeMirrorResets.toWire());
    }
    // qits-3957, additive: absent while the host names none
    if (builderMemory != null) {
      map.put(Field.BUILDER_MEMORY, builderMemory);
    }
    return map;
  }

  /**
   * The keys out of {@code ack}; every absent one is null (or {@link SlotImages#NONE}) — {@code
   * nodeMirror} too, which means off, and {@code nodeMirrorResets}, which means none.
   */
  public static SystemRunnerAck of(Ack ack) {
    return of(ack.extensions());
  }

  /**
   * The keys out of an {@code Ack}'s extension map.
   *
   * @throws IllegalArgumentException when a key holds the wrong shape
   */
  public static SystemRunnerAck of(Map<String, Object> extensions) {
    Map<String, Object> images = WireMaps.object(extensions, Field.SLOT_IMAGES);
    SlotImages slotImages =
        images == null
            ? SlotImages.NONE
            : new SlotImages(
                WireMaps.str(images, Field.WORKSPACE),
                WireMaps.str(images, Field.DESK),
                WireMaps.str(images, Field.AGENT),
                WireMaps.str(images, Field.RELEASE));
    Map<String, Object> mirror = WireMaps.object(extensions, Field.NODE_MIRROR);
    Map<String, Object> resets = WireMaps.object(extensions, Field.NODE_MIRROR_RESETS);
    return new SystemRunnerAck(
        slotImages,
        WireMaps.str(extensions, Field.PROBE_IMAGE),
        WireMaps.nullableStringMap(extensions, Field.REGISTRY_MIRRORS),
        mirror == null ? null : NodeMirror.of(mirror),
        resets == null ? null : NodeMirrorResets.of(resets),
        builderMemory(extensions));
  }

  /**
   * {@code builderMemory} out of the map (qits-3957): null when absent.
   *
   * @throws IllegalArgumentException when it is not a whole non-negative number of MB
   */
  static Integer builderMemory(Map<String, Object> extensions) {
    Number n = WireMaps.number(extensions, Field.BUILDER_MEMORY);
    if (n == null) {
      return null;
    }
    double d = n.doubleValue();
    if (d < 0 || d != Math.rint(d) || d > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          Field.BUILDER_MEMORY + " is not a whole number of MB: " + n);
    }
    return (int) d;
  }
}
