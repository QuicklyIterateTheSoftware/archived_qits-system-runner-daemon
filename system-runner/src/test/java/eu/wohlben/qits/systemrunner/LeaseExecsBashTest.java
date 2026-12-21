package eu.wohlben.qits.systemrunner;

/** {@link LeaseExecsTest} with bash as the container's {@code sh}. */
class LeaseExecsBashTest extends LeaseExecsTest {

  @Override
  String shell() {
    return "/bin/bash";
  }
}
