package io.mienks.resilience.admissioncontroller

import cats.effect.{Clock, Ref, Sync}
import cats.syntax.all._
import cats.{ApplicativeThrow, Monad}

import scala.concurrent.duration._
import scala.util.control.NoStackTrace
import scala.util.hashing.MurmurHash3

/** Admission control that turns away whole keys instead of random calls.
  *
  * [[AdmissionController]] rejects each call with a probability, so under overload every key (a user, a device, a
  * tenant) loses some of its calls, and when rejected calls are sent to a fallback each key is split between the two
  * paths. This controller keeps a '''share''' of the key space in `[0, 1]` and turns away exactly the keys whose rank
  * is below it. A key is either admitted or turned away; every instance holding the same share turns away the same
  * keys; and growing the share only adds keys, shrinking it only returns them.
  *
  * Once an epoch the share follows the failure ratio of the calls it admitted:
  *   - above `threshold` in the outcomes since the last rise, at least `spacingEpochs` after it: it rises by `gain`
  *     times the ratio, applied to the part of the key space still admitted, up to `ceiling`;
  *   - above `quiet` within the last `quietEpochs`: it holds;
  *   - otherwise it returns `returnPerEpoch` of the key space each epoch.
  *
  * Calls turned away are not recorded. Turning keys away removes their calls from the ratio, so once the share covers
  * the excess the ratio falls and the share stops rising. It then holds until the downstream has been quiet for
  * `quietEpochs`, and returns gradually; a ratio above `threshold` on the way back raises it again. This is what keeps
  * keys from flapping between admitted and turned away, and the controller from latching on its own rejections, which a
  * probabilistic controller has to trade off through `k`.
  *
  * The rule is pure ([[KeyedAdmissionController.advance]] over each epoch's [[KeyedAdmissionController.Counts]]), so
  * callers that aggregate counts across instances, for example in a shared store, can run the same rule on the sum and
  * apply one share everywhere.
  */
trait KeyedAdmissionController[F[_]] {

  /** Whether a call for a key of this rank is admitted. The rank is fixed per key, in `[0, 1)`: see
    * [[KeyedAdmissionController.rankOf]].
    */
  def allow(rank: Double): F[Boolean]

  /** Records the outcome of an admitted call. Calls that were turned away must not be recorded. */
  def record(isFailure: Boolean): F[Unit]

  /** The fraction of the key space currently turned away. */
  def share: F[Double]

  /** The failure ratio of admitted calls the share was last advanced on, or `None` while too few calls were admitted.
    */
  def failureRatio: F[Option[Double]]
}

object KeyedAdmissionController {

  object syntax {

    implicit final class KeyedAdmissionControllerOps[F[_]](private val self: KeyedAdmissionController[F])
        extends AnyVal {

      /** Gate `fa` by the key's rank, recording its classified outcome when admitted. A key turned away gets `orElse`,
        * which is not recorded.
        */
      def protect[A](rank: Double)(fa: F[A], isFailure: A => Boolean, orElse: => F[A])(implicit F: Monad[F]): F[A] =
        self.allow(rank).flatMap {
          case true  => fa.flatTap(a => self.record(isFailure = isFailure(a)))
          case false => orElse
        }
    }
  }

  /** @param threshold
    *   failure ratio of admitted calls above which the share rises
    * @param quiet
    *   failure ratio under which the downstream counts as quiet; at most `threshold`
    * @param minCalls
    *   a ratio is read over the fewest recent complete epochs that hold this many admitted calls; until then there is
    *   no ratio, which counts as quiet
    * @param epoch
    *   how often the share is advanced
    * @param gain
    *   a rise turns away `gain` times the ratio, of the key space still admitted
    * @param spacingEpochs
    *   epochs between rises, so that each rise is judged on outcomes from after the previous one
    * @param ceiling
    *   the most of the key space the share reaches
    * @param quietEpochs
    *   quiet epochs before the share starts to return
    * @param returnPerEpoch
    *   how much of the key space returns each epoch after that
    */
  final case class Config(
      threshold: Double,
      quiet: Double,
      minCalls: Long,
      epoch: FiniteDuration = 5.seconds,
      gain: Double = 1.25,
      spacingEpochs: Long = 3,
      ceiling: Double = 0.5,
      quietEpochs: Long = 24,
      returnPerEpoch: Double = 0.1 / 12
  ) {

    def validate: Either[Throwable, Unit] =
      for {
        _ <- check(threshold > 0.0 && threshold < 1.0, s"threshold must be in (0, 1), got: $threshold")
        _ <- check(quiet >= 0.0 && quiet <= threshold, s"quiet must be in [0, threshold], got: $quiet")
        _ <- check(minCalls > 0, s"minCalls must be positive, got: $minCalls")
        _ <- check(epoch > Duration.Zero, s"epoch must be positive, got: $epoch")
        _ <- check(gain > 0.0, s"gain must be positive, got: $gain")
        _ <- check(spacingEpochs >= 1, s"spacingEpochs must be at least 1, got: $spacingEpochs")
        _ <- check(ceiling > 0.0 && ceiling <= 1.0, s"ceiling must be in (0, 1], got: $ceiling")
        _ <- check(quietEpochs >= 1, s"quietEpochs must be at least 1, got: $quietEpochs")
        _ <- check(
          returnPerEpoch > 0.0 && returnPerEpoch <= 1.0,
          s"returnPerEpoch must be in (0, 1], got: $returnPerEpoch"
        )
      } yield ()

    /** Complete epochs kept for the ratio: long enough to cover the quiet period. */
    private[admissioncontroller] def historyEpochs: Int = quietEpochs.toInt

    /** After this many empty epochs the share is back to zero, whatever it was: the last outcomes leave the history,
      * the quiet period that follows them ends, and the share returns.
      */
    private[admissioncontroller] def epochsToReturn: Long =
      historyEpochs + quietEpochs + math.ceil(1.0 / returnPerEpoch).toLong + 1
  }

  /** Admitted calls and their failures during one or more epochs. */
  final case class Counts(calls: Long, failures: Long) {
    def +(other: Counts): Counts = Counts(calls + other.calls, failures + other.failures)
  }

  object Counts {
    val zero: Counts = Counts(0L, 0L)
  }

  /** The share, and what the rule remembers between epochs. */
  final case class State(share: Double, lastRiseEpoch: Long, lastNotQuietEpoch: Long)

  object State {
    val initial: State = State(share = 0.0, lastRiseEpoch = Long.MinValue / 2, lastNotQuietEpoch = Long.MinValue / 2)
  }

  /** The failure ratio over the fewest recent complete epochs, newest first, that hold `minCalls` calls. */
  def ratio(newestFirst: List[Counts], minCalls: Long): Option[Double] =
    newestFirst
      .scanLeft(Counts.zero)(_ + _)
      .drop(1)
      .find(_.calls >= minCalls)
      .map(c => c.failures.toDouble / c.calls.toDouble)

  /** Advances the share into `epoch`, given the complete epochs before it, newest first (`epoch - 1` first).
    *
    * A rise reads only the epochs since the last rise, so each rise is judged on outcomes from after the previous one,
    * never twice on the same failures; holding reads every epoch kept.
    */
  def advance(config: Config, state: State, epoch: Long, newestFirst: List[Counts]): State = {
    val sinceRise = newestFirst.take(math.min(epoch - state.lastRiseEpoch, newestFirst.size.toLong).toInt)
    val riseRatio = ratio(sinceRise, config.minCalls)
    val holdRatio = ratio(newestFirst, config.minCalls)
    val spacedOut = epoch - state.lastRiseEpoch >= config.spacingEpochs
    (riseRatio, holdRatio) match {
      case (Some(r), _) if r > config.threshold && spacedOut =>
        val raised = math.min(config.ceiling, state.share + config.gain * r * (1.0 - state.share))
        State(share = math.max(state.share, raised), lastRiseEpoch = epoch, lastNotQuietEpoch = epoch)

      case (_, Some(r)) if r > config.quiet =>
        state.copy(lastNotQuietEpoch = epoch)

      case _ if epoch - state.lastNotQuietEpoch < config.quietEpochs =>
        state

      case _ =>
        state.copy(share = math.max(0.0, state.share - config.returnPerEpoch))
    }
  }

  /** A rank in `[0, 1)` for a key, from its MurmurHash3. Callers with their own order of keys (for example a shard's
    * hash range) can pass that instead: any rank works as long as it is fixed per key.
    */
  def rankOf(key: String): Double =
    (MurmurHash3.stringHash(key).toLong & 0xffffffffL).toDouble / 4294967296.0

  /** Build a [[KeyedAdmissionController]], validating `config` first. */
  def apply[F[_]: Sync](config: Config): F[KeyedAdmissionController[F]] =
    for {
      _          <- ApplicativeThrow[F].fromEither(config.validate)
      controller <- unsafe(config = config)
    } yield controller

  def unsafe[F[_]: Sync](config: Config): F[KeyedAdmissionController[F]] =
    for {
      now    <- Clock[F].monotonic
      window <- Ref.of[F, Window](Window.start(epoch = now.toNanos / config.epoch.toNanos))
    } yield new Default[F](config = config, window = window)

  /** The epoch being counted, the complete epochs before it (newest first, at most `quietEpochs`), and the rule's
    * state.
    */
  private[admissioncontroller] final case class Window(
      epoch: Long,
      current: Counts,
      newestFirst: List[Counts],
      state: State
  ) {

    def roll(config: Config, to: Long): Window =
      if (to <= epoch) this
      else {
        val keep = config.historyEpochs
        // Beyond `epochsToReturn` empty epochs nothing is remembered and the share is zero, so skip ahead: the result
        // is the same as rolling one epoch at a time.
        val (from, completed) =
          if (to - epoch > config.epochsToReturn) (to - config.epochsToReturn, Nil)
          else (epoch + 1, (current :: newestFirst).take(keep))

        val (history, advanced) =
          (from to to).foldLeft((completed, state)) { case ((counts, st), e) =>
            val next = advance(config, st, e, counts)
            (if (e < to) (Counts.zero :: counts).take(keep) else counts, next)
          }

        Window(epoch = to, current = Counts.zero, newestFirst = history, state = advanced)
      }

    def recorded(isFailure: Boolean): Window =
      copy(current = Counts(current.calls + 1, current.failures + (if (isFailure) 1L else 0L)))
  }

  private[admissioncontroller] object Window {
    def start(epoch: Long): Window = Window(epoch, Counts.zero, Nil, State.initial)
  }

  private def check(cond: Boolean, msg: String): Either[Throwable, Unit] =
    Either.cond(cond, (), new IllegalArgumentException(msg) with NoStackTrace)

  private final class Default[F[_]: Sync](config: Config, window: Ref[F, Window]) extends KeyedAdmissionController[F] {

    private val epochNanos = config.epoch.toNanos

    // Elapsed time, not wall time: a clock adjustment must neither freeze the epochs nor skip them.
    private val currentEpoch: F[Long] = Clock[F].monotonic.map(_.toNanos / epochNanos)

    private val rolled: F[Window] =
      currentEpoch.flatMap { epoch =>
        window.get.flatMap { w =>
          if (w.epoch >= epoch) w.pure[F]
          else window.updateAndGet(_.roll(config, epoch))
        }
      }

    override def allow(rank: Double): F[Boolean] =
      rolled.map(w => rank >= w.state.share)

    override def record(isFailure: Boolean): F[Unit] =
      currentEpoch.flatMap(epoch => window.update(_.roll(config, epoch).recorded(isFailure = isFailure)))

    override def share: F[Double] =
      rolled.map(_.state.share)

    override def failureRatio: F[Option[Double]] =
      rolled.map(w => ratio(w.newestFirst, config.minCalls))
  }
}
