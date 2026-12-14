package io.mienks.resilience.charts.keyedadmissioncontroller

import cats.effect.std.Random
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all._
import io.mienks.resilience.admissioncontroller.{AdmissionController, KeyedAdmissionController}
import io.mienks.resilience.charts.{Backend, Chart, Column, Component, Meter, Recording, Timeline}

import java.util.concurrent.atomic.AtomicIntegerArray
import scala.concurrent.duration._

/** Drives each [[Scenario]] with keyed clients through a controller in front of a simulated [[Backend]], and measures
  * how often a key bounces: switches between the backend and the fallback more than once within a second. A key that
  * moves once, and stays, is not bouncing.
  */
object Simulation {

  // One fiber per key, each offering a call every KeyInterval: ~800 rps in all, above the degraded capacity so there
  // is excess to turn away, and below the healthy capacity so everything is admitted once the backend recovers.
  private val NumberOfKeys: Int           = 100
  private val KeyInterval: FiniteDuration = 125.millis

  private val SamplePeriod: FiniteDuration = 100.millis

  // Long enough for each key to call ~8 times, so a key can show up as bouncing.
  private val BounceWindow: FiniteDuration = 1.second

  // Fixed seed keeps the backend's overflow failures and the probabilistic controller's draws reproducible.
  private val Seed: Long = 42L

  private val Admitted: Int   = 1
  private val TurnedAway: Int = 2

  val component: Component =
    Component(
      name = "keyed-admission-controller",
      charts = Scenario.all.map { scenario =>
        Chart(name = scenario.name, description = scenario.description, simulate = run(scenario))
      }
    )

  /** The controller under test, reduced to what the simulation needs. */
  private final case class Gate(
      allow: Int => IO[Boolean],
      record: Boolean => IO[Unit],
      turnedAway: IO[Double],
      failureRatio: IO[Double]
  )

  private def gate(controller: Scenario.Controller, ranks: Vector[Double]): Resource[IO, Gate] =
    controller match {
      case Scenario.Controller.Keyed(config) =>
        Resource.eval(KeyedAdmissionController[IO](config)).map { keyed =>
          Gate(
            allow = key => keyed.allow(ranks(key)),
            record = isFailure => keyed.record(isFailure = isFailure),
            turnedAway = keyed.share,
            failureRatio = keyed.failureRatio.map(_.getOrElse(0.0))
          )
        }
      case Scenario.Controller.Probabilistic(config) =>
        Resource.eval(Random.scalaUtilRandomSeedLong[IO](Seed).flatMap(AdmissionController[IO](config, _))).map {
          probabilistic =>
            Gate(
              allow = _ => probabilistic.allow,
              // A local rejection is recorded as a failure too, as AdmissionController.protect does.
              record = isFailure => probabilistic.record(isFailure = isFailure).void,
              turnedAway = probabilistic.rejectionProbability,
              failureRatio = probabilistic.failureRatio
            )
        }
    }

  def run(scenario: Scenario): IO[Recording] =
    for {
      timeline <- Timeline.create[Sample]
      offered  <- Meter.create
      admitted <- Meter.create
      accepted <- Meter.create
      paths    <- IO(new KeyPaths(NumberOfKeys))
      bounced  <- Ref[IO].of(0.0)
      ranks         = Vector.tabulate(NumberOfKeys)(key => KeyedAdmissionController.rankOf(s"key-$key"))
      probabilistic = scenario.controller match {
        case _: Scenario.Controller.Probabilistic => true
        case _: Scenario.Controller.Keyed         => false
      }
      simulation = for {
        backend <- Backend.start(schedule = scenario.phases, seed = Seed)
        g       <- gate(scenario.controller, ranks)

        offerCall = (key: Int) =>
          offered.mark >> g.allow(key).flatMap {
            case true =>
              IO(paths.took(key, Admitted)) >> admitted.mark >>
                backend.call.flatTap(ok => accepted.mark.whenA(ok)).flatMap(ok => g.record(!ok))
            case false =>
              IO(paths.took(key, TurnedAway)) >> g.record(true).whenA(probabilistic)
          } >> IO.sleep(KeyInterval)

        // Spread the keys' first calls over one interval, so the offered load is smooth.
        _ <- (0 until NumberOfKeys).toList.traverse_ { key =>
          (IO.sleep(KeyInterval * key.toLong / NumberOfKeys.toLong) >> offerCall(key).foreverM).background
        }

        _ <- (IO.sleep(BounceWindow) >> IO(paths.bouncedSinceLastRead()).flatMap(bounced.set)).foreverM.background

        _ <- timeline.sampleEvery(SamplePeriod) {
          (
            offered.perSecond,
            admitted.perSecond,
            accepted.perSecond,
            backend.baseCapacity,
            g.turnedAway,
            g.failureRatio,
            bounced.get
          ).mapN { (offeredRps, admittedRps, acceptedRps, capacity, turnedAway, failureRatio, bouncedFraction) =>
            Sample(
              offeredRps = offeredRps,
              admittedRps = admittedRps,
              acceptedRps = acceptedRps,
              capacityRps = capacity.perSecond,
              turnedAway = turnedAway,
              failureRatio = failureRatio,
              bouncedKeys = bouncedFraction
            )
          }
        }
      } yield ()

      _         <- simulation.surround(IO.sleep(scenario.totalDuration))
      recording <- timeline.recording(
        Column(name = "offered_rps", value = _.offeredRps),
        Column(name = "admitted_rps", value = _.admittedRps),
        Column(name = "accepted_rps", value = _.acceptedRps),
        Column(name = "capacity_rps", value = _.capacityRps),
        Column(name = "turned_away", value = _.turnedAway),
        Column(name = "failure_ratio", value = _.failureRatio),
        Column(name = "bounced_keys", value = _.bouncedKeys)
      )
    } yield recording

  /** Each key's last path and how many times it switched path since the last read. */
  private final class KeyPaths(keys: Int) {
    private val last     = new AtomicIntegerArray(keys)
    private val switches = new AtomicIntegerArray(keys)
    private val called   = new AtomicIntegerArray(keys)

    def took(key: Int, path: Int): Unit = {
      called.set(key, 1)
      val previous = last.getAndSet(key, path)
      if (previous != 0 && previous != path) { val _ = switches.incrementAndGet(key) }
    }

    /** The fraction of the keys that called since the last read which switched path more than once; resets them. */
    def bouncedSinceLastRead(): Double = {
      val seen    = (0 until keys).filter(key => called.getAndSet(key, 0) == 1)
      val bounced = (0 until keys).map(key => switches.getAndSet(key, 0)).zipWithIndex.count { case (n, key) =>
        n > 1 && seen.contains(key)
      }
      if (seen.isEmpty) 0.0 else bounced.toDouble / seen.size.toDouble
    }
  }

  /** One sampled point.
    *
    * @param turnedAway
    *   the keyed controller's share of the key space turned away, or the probabilistic controller's rejection
    *   probability, in `[0, 1]`
    * @param failureRatio
    *   the controller's failure ratio of admitted calls in `[0, 1]`
    * @param bouncedKeys
    *   the fraction of the keys that called during the last completed second which switched between the backend and the
    *   fallback more than once
    */
  final case class Sample(
      offeredRps: Double,
      admittedRps: Double,
      acceptedRps: Double,
      capacityRps: Double,
      turnedAway: Double,
      failureRatio: Double,
      bouncedKeys: Double
  )
}
