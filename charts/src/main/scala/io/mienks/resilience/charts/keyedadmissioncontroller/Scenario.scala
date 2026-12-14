package io.mienks.resilience.charts.keyedadmissioncontroller

import cats.data.NonEmptyList
import io.mienks.resilience.Rate
import io.mienks.resilience.Rate.syntax._
import io.mienks.resilience.admissioncontroller.{AdmissionController, KeyedAdmissionController}
import io.mienks.resilience.charts.Backend

import scala.concurrent.duration._

/** A closed-loop run with keyed clients: every client is one key, with a fixed rank, offering calls through a
  * controller to a [[Backend]] whose capacity follows `phases`. A call admitted above the backend's hard ceiling fails,
  * which is the signal the controller reacts to; a call the controller turns away goes to a fallback and is not
  * recorded.
  *
  * @param name
  *   slug used for output file names
  * @param description
  *   one-line caption rendered on the chart
  * @param controller
  *   the controller under test: keyed, or the probabilistic one for comparison
  * @param phases
  *   ordered backend-capacity phases (see [[Backend.Phase]]); the head phase's duration includes the warmup
  */
final case class Scenario(
    name: String,
    description: String,
    controller: Scenario.Controller,
    phases: NonEmptyList[Backend.Phase]
) {
  def totalDuration: FiniteDuration = phases.toList.map(_.duration).reduce(_ + _)
}

object Scenario {

  sealed trait Controller extends Product with Serializable

  object Controller {
    final case class Keyed(config: KeyedAdmissionController.Config) extends Controller

    final case class Probabilistic(config: AdmissionController.Config) extends Controller
  }

  // Settle time spent in the first phase before the scripted capacity changes begin; folded into each head duration.
  private val Warmup: FiniteDuration = 500.millis

  // Epochs of 100 ms so a run takes seconds: with ~800 rps offered, every epoch holds ~80 calls, above `minCalls`.
  // The ceiling leaves room to cover the deepest overload below (300 of ~800 rps admitted: 62.5% turned away).
  private val KeyedConfig: KeyedAdmissionController.Config =
    KeyedAdmissionController.Config(
      threshold = 0.05,
      quiet = 0.01,
      minCalls = 50,
      epoch = 100.millis,
      gain = 1.25,
      spacingEpochs = 3,
      ceiling = 0.9,
      quietEpochs = 10,
      returnPerEpoch = 0.02
    )

  // The admission-controller charts' configuration, so the comparison runs the controller as charted there.
  private val ProbabilisticConfig: AdmissionController.Config =
    AdmissionController.Config(
      measurementStrategy = AdmissionController.MeasurementStrategy.TimeBasedSlidingWindow(
        numberOfBuckets = 4,
        bucketSize = 25.millis,
        minNumberOfCalls = 20
      ),
      k = 2.0
    )

  // Capacity comfortably above the offered load (~800 rps, see Simulation) keeps the backend healthy.
  private val Healthy: Rate  = 1200.perSecond
  private val Degraded: Rate = 300.perSecond

  private val overloadPhases: NonEmptyList[Backend.Phase] =
    NonEmptyList.of(
      Backend.Phase(hardCeiling = Healthy, softCeilings = Nil, duration = Warmup + 1.second),
      Backend.Phase(hardCeiling = Degraded, softCeilings = Nil, duration = 5.seconds),
      Backend.Phase(hardCeiling = Healthy, softCeilings = Nil, duration = 5.seconds)
    )

  private val overloadAndRecovery: Scenario =
    Scenario(
      name = "overload-and-recovery",
      description =
        "Capacity drops below the offered load, then recovers. The turned-away share rises in spaced steps until " +
          "the failures stop, holds through the quiet period, and returns gradually. Each key moves to the fallback and " +
          "back about once: almost no key bounces between the two (a few at the edge of the share, while it adjusts).",
      controller = Controller.Keyed(KeyedConfig),
      phases = overloadPhases
    )

  private val flappingCapacity: Scenario =
    Scenario(
      name = "flapping-capacity",
      description =
        "Capacity flaps between degraded and healthy every 750 ms. The share does not follow each dip: it rises on " +
          "failures since its last rise, holds while failures keep coming back, and returns once capacity stays " +
          "healthy, so almost no key bounces between paths.",
      controller = Controller.Keyed(KeyedConfig),
      phases = NonEmptyList(
        Backend.Phase(hardCeiling = Healthy, softCeilings = Nil, duration = Warmup + 1.second),
        List
          .fill(4)(
            List(
              Backend.Phase(hardCeiling = Degraded, softCeilings = Nil, duration = 750.millis),
              Backend.Phase(hardCeiling = Healthy, softCeilings = Nil, duration = 750.millis)
            )
          )
          .flatten :+ Backend.Phase(hardCeiling = Healthy, softCeilings = Nil, duration = 4.seconds)
      )
    )

  private val probabilisticComparison: Scenario =
    Scenario(
      name = "probabilistic-comparison",
      description =
        "The same overload and recovery through the probabilistic AdmissionController (k=2), for comparison: it " +
          "turns away calls at random, so while it sheds most keys bounce between the backend and the fallback, and " +
          "it admits about twice the capacity (k=2), so many admitted calls still fail.",
      controller = Controller.Probabilistic(ProbabilisticConfig),
      phases = overloadPhases
    )

  val all: List[Scenario] = List(overloadAndRecovery, flappingCapacity, probabilisticComparison)
}
