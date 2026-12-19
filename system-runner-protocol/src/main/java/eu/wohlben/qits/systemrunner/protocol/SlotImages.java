package eu.wohlben.qits.systemrunner.protocol;

/**
 * The image repository prefix each slot type's lease image must start with, as qits-system pins
 * them in its {@code Ack} ({@link SystemRunnerAck#slotImages()}). A lease whose image does not
 * start with its type's prefix is refused; a null prefix refuses every lease of that type. A {@code
 * ci} prefix from a host before qits-4010 or an {@code agent} prefix from a host before qits-4213
 * is ignored: both slot types are removed.
 *
 * @param workspace the workspace image's prefix
 * @param desk the project-agent image's prefix
 * @param release the release step images' prefix (qits-3372), a repository directory such as
 *     {@code registry.qits.<d>/qits/build-images}; null from a host that names none
 */
public record SlotImages(String workspace, String desk, String release) {

  /** None known: every lease is refused until an {@code Ack} names them. */
  public static final SlotImages NONE = new SlotImages(null, null, null);

  /** {@code type}'s prefix, or null. */
  public String of(SlotType type) {
    return switch (type) {
      case WORKSPACE -> workspace;
      case DESK -> desk;
      case RELEASE, IMAGE_BUILD -> release;
    };
  }
}
