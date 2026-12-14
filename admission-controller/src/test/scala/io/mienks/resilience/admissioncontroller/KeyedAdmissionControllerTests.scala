package io.mienks.resilience.admissioncontroller

import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.syntax.all._
import io.mienks.resilience.admissioncontroller.KeyedAdmissionController.syntax._
import io.mienks.resilience.admissioncontroller.KeyedAdmissionController.{Config, Counts, State}
import munit.CatsEffectSuite

import scala.concurrent.duration._

class KeyedAdmissionControllerTests extends CatsEffectSuite {

  private val config = Config(
    threshold = 0.05,
    quiet = 0.01,
    minCalls = 100,
    epoch = 1.second,
    gain = 1.25,
    spacingEpochs = 2,
    ceiling = 0.5,
    quietEpochs = 3,
    returnPerEpoch = 0.1
  )

  /** Records `calls` admitted calls, `failures` of them failed, then moves into the next epoch. */
  private def epoch(controller: KeyedAdmissionController[IO], calls: Int, failures: Int): IO[Double] =
    controller.record(isFailure = true).replicateA_(failures) *>
      controller.record(isFailure = false).replicateA_(calls - failures) *>
      IO.sleep(config.epoch) *>
      controller.share

  private def run[A](test: KeyedAdmissionController[IO] => IO[A]): IO[A] =
    TestControl.executeEmbed(KeyedAdmissionController[IO](config).flatMap(test))

  private def assertShare(obtained: Double, expected: Double)(implicit loc: munit.Location): Unit =
    assertEqualsDouble(obtained, expected, 1e-9)

  private def assertShares(obtained: List[Double], expected: List[Double])(implicit loc: munit.Location): Unit = {
    assertEquals(obtained.size, expected.size)
    obtained.zip(expected).foreach { case (o, e) => assertShare(o, e) }
  }

  test("admits every key while admitted calls succeed") {
    run { controller =>
      for {
        share   <- epoch(controller, calls = 1000, failures = 0)
        lowest  <- controller.allow(0.0)
        highest <- controller.allow(0.999)
      } yield {
        assertShare(share, 0.0)
        assert(lowest)
        assert(highest)
      }
    }
  }

  test("turns away the lowest-ranked keys once failures pass the threshold") {
    run { controller =>
      for {
        share <- epoch(controller, calls = 1000, failures = 200)
        below <- controller.allow(0.1)
        above <- controller.allow(0.3)
        again <- controller.allow(0.1)
      } yield {
        assertShare(share, 1.25 * 0.2)
        assert(!below)
        assert(above)
        assert(!again)
      }
    }
  }

  test("waits spacingEpochs between rises, then rises on what is still admitted") {
    run { controller =>
      for {
        first  <- epoch(controller, calls = 1000, failures = 200)
        held   <- epoch(controller, calls = 1000, failures = 200)
        second <- epoch(controller, calls = 1000, failures = 200)
      } yield {
        assertShare(first, 0.25)
        assertShare(held, 0.25)
        assertShare(second, 0.25 + 1.25 * 0.2 * 0.75)
      }
    }
  }

  test("never rises above the ceiling") {
    run { controller =>
      for {
        shares <- epoch(controller, calls = 1000, failures = 1000).replicateA(8)
      } yield assertShare(shares.last, config.ceiling)
    }
  }

  test("does not latch or flap: holds while the downstream recovers, then returns gradually") {
    run { controller =>
      for {
        raised <- epoch(controller, calls = 1000, failures = 200)
        after  <- epoch(controller, calls = 1000, failures = 0).replicateA(6)
      } yield {
        assertShare(raised, 0.25)
        // quiet since the rise: held for quietEpochs, then 0.1 of the key space an epoch
        assertShares(after, List(0.25, 0.25, 0.15, 0.05, 0.0, 0.0))
      }
    }
  }

  test("a failure ratio above quiet on the way back holds the share again") {
    run { controller =>
      for {
        _       <- epoch(controller, calls = 1000, failures = 200)
        _       <- epoch(controller, calls = 1000, failures = 0).replicateA(3)
        noisy   <- epoch(controller, calls = 1000, failures = 30)
        holding <- epoch(controller, calls = 1000, failures = 0).replicateA(2)
      } yield {
        assertShare(noisy, 0.15)
        assertShares(holding, List(0.15, 0.15))
      }
    }
  }

  test("rises again only on outcomes since the last rise, not twice on the same failures") {
    run { controller =>
      for {
        raised <- epoch(controller, calls = 1000, failures = 200)
        _      <- IO.sleep(config.epoch * 2)
        later  <- controller.share
      } yield {
        assertShare(raised, 0.25)
        // spacing has passed, but nothing was admitted since the rise: hold, don't rise on the old failures
        assertShare(later, 0.25)
      }
    }
  }

  test("rolling over a gap at once gives the same share as rolling one epoch at a time") {
    import KeyedAdmissionController.Window
    val longQuiet = config.copy(quietEpochs = 24)
    val start     =
      (1 to 100).foldLeft(Window.start(0L))((w, i) => w.recorded(isFailure = i <= 20))
    (1 to 120).foreach { gap =>
      val atOnce   = start.roll(longQuiet, gap.toLong)
      val oneByOne = (1 to gap).foldLeft(start)((w, e) => w.roll(longQuiet, e.toLong))
      assertEqualsDouble(atOnce.state.share, oneByOne.state.share, 1e-9, s"gap $gap")
    }
  }

  test("a sub-millisecond epoch works") {
    TestControl
      .executeEmbed(
        KeyedAdmissionController[IO](config.copy(epoch = 500.microseconds)).flatMap { controller =>
          controller.record(isFailure = true).replicateA_(200) *> IO.sleep(1.millisecond) *> controller.share
        }
      )
      .map(share => assertShare(share, config.ceiling))
  }

  test("returns to zero after a long idle period") {
    run { controller =>
      for {
        raised <- epoch(controller, calls = 1000, failures = 1000)
        _      <- IO.sleep(1.hour)
        share  <- controller.share
      } yield {
        assertShare(raised, config.ceiling)
        assertShare(share, 0.0)
      }
    }
  }

  test("reads no ratio until minCalls admitted calls, so a handful of failures moves nothing") {
    run { controller =>
      epoch(controller, calls = 10, failures = 10).map(share => assertShare(share, 0.0))
    }
  }

  test("protect turns a key away without running or recording it") {
    run { controller =>
      for {
        _   <- epoch(controller, calls = 1000, failures = 200)
        ran <- Ref[IO].of(0)
        guard = (rank: Double, failed: Boolean) =>
          controller.protect(rank)(
            fa = ran.update(_ + 1).as(if (failed) "failed" else "ok"),
            isFailure = (_: String) == "failed",
            orElse = IO.pure("fallback")
          )
        away  <- guard(0.1, true).replicateA(1000)
        in    <- guard(0.9, false).replicateA(1000)
        runs  <- ran.get
        _     <- IO.sleep(config.epoch)
        ratio <- controller.failureRatio
      } yield {
        assertEquals(away.distinct, List("fallback"))
        assertEquals(in.distinct, List("ok"))
        assertEquals(runs, 1000)
        // only the admitted calls count: the 1000 turned away would otherwise make it 0.5
        assertEquals(ratio, Some(0.0))
      }
    }
  }

  test("advance and ratio are the rule, usable on counts aggregated elsewhere") {
    IO {
      val counts = List(Counts(50, 10), Counts(100, 0), Counts(1000, 1000))
      assertEquals(KeyedAdmissionController.ratio(counts, minCalls = 100), Some(10.0 / 150.0))
      assertEquals(KeyedAdmissionController.ratio(counts.take(1), minCalls = 100), None)

      val raised =
        KeyedAdmissionController.advance(config, State.initial, epoch = 7, newestFirst = List(Counts(1000, 200)))
      assertEqualsDouble(raised.share, 0.25, 1e-9)
      assertEquals(raised.lastRiseEpoch, 7L)
    }
  }

  test("rankOf is fixed per key and spreads keys evenly") {
    IO {
      val keys  = (0 until 20000).map(i => s"device-$i")
      val ranks = keys.map(KeyedAdmissionController.rankOf)
      assert(ranks.forall(r => r >= 0.0 && r < 1.0))
      assertEquals(keys.map(KeyedAdmissionController.rankOf), ranks)
      val quarter = ranks.count(_ < 0.25).toDouble / ranks.size
      assert(quarter > 0.23 && quarter < 0.27, s"quarter = $quarter")
    }
  }

  test("config validation rejects inconsistent settings") {
    IO {
      assert(config.validate.isRight)
      assert(config.copy(quiet = 0.1).validate.isLeft)
      assert(config.copy(threshold = 0.0, quiet = 0.0).validate.isLeft)
      assert(config.copy(ceiling = 1.5).validate.isLeft)
      assert(config.copy(minCalls = 0).validate.isLeft)
      assert(config.copy(returnPerEpoch = 0.0).validate.isLeft)
    }
  }
}
