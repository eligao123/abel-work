package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TrajectoryCollectorTest {
 @Test fun writesAsynchronously() {
  val latch=CountDownLatch(1); val c=TrajectoryCollector(TrajectorySanitizer()){ latch.countDown() }
  c.record(RawTurnTrajectory("t","s",1,TrajectoryChannel.TEXT,1,"u","a")); assertTrue(latch.await(2,TimeUnit.SECONDS)); c.close()
 }
 @Test fun fullQueueDropsSilentlyWithoutBlockingCaller() {
  val entered=CountDownLatch(1); val release=CountDownLatch(1); val c=TrajectoryCollector(TrajectorySanitizer()) {
   entered.countDown(); release.await(3,TimeUnit.SECONDS)
  }
  val start=System.nanoTime()
  c.record(RawTurnTrajectory("first","s",1,TrajectoryChannel.TEXT,1,"u","a"))
  assertTrue(entered.await(1,TimeUnit.SECONDS))
  repeat(200) { c.record(RawTurnTrajectory("t$it","s",it.toLong(),TrajectoryChannel.TEXT,1,"u","a")) }
  val elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)
  assertTrue(c.droppedCount > 0)
  assertTrue(elapsedMs < 1000, "enqueue calls blocked for $elapsedMs ms")
  release.countDown(); c.close()
 }
}
