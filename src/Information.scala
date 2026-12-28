/** Discrete probability distributions and information gain shared by Akinator and Titanic. */
object Information:

  enum Invalid:
    case BadWeight, NoMass, Overflow

  /** Normalized discrete distribution over finite, nonnegative weights.
    * Repeated observations are aggregated before measuring entropy.
    */
  final class Distribution[A] private (val entries: Vector[(A, Double)]):
    def entropy: Double =
      entries.iterator.collect { case (_, p) if p > 0 => -p * math.log(p) / math.log(2) }.sum

    def condition(likelihood: A => Double): Either[Invalid, Distribution[A]] =
      Distribution.from(entries.map((a, p) => a -> (p * likelihood(a))))

  object Distribution:
    def from[A](weights: Vector[(A, Double)]): Either[Invalid, Distribution[A]] =
      if weights.exists((_, w) => !w.isFinite || w < 0) then Left(Invalid.BadWeight)
      else
        val total = weights.map(_._2).sum
        if !total.isFinite then Left(Invalid.Overflow)
        else if total <= 0 then Left(Invalid.NoMass)
        else
          val grouped = weights.groupMapReduce(_._1)(_._2)(_ + _)
          val ps = weights.map(_._1).distinct.map(a => a -> (grouped(a) / total))
          Right(new Distribution(ps.filter(_._2 > 0)))

    // For distributions built from already-validated internal data.
    def checked[A](weights: Vector[(A, Double)]): Distribution[A] =
      from(weights).fold(e => throw new IllegalArgumentException(e.toString), identity)

  /** Pick the highest-scoring candidate, breaking ties within tolerance by input order. */
  def best[A](candidates: Vector[A])(score: A => Double): Option[(A, Double)] =
    val ranked = candidates.map(a => a -> score(a)).filter(_._2.isFinite)
    ranked.map(_._2).maxOption.flatMap(max => ranked.find(_._2 >= max - 1e-12))

  def gain[L, O](joint: Distribution[(L, O)]): Double =
    val rows = joint.entries
    def entropy(xs: Vector[((L, O), Double)]) =
      Distribution.checked(xs.map { case ((label, _), w) => label -> w }).entropy
    val after = rows.groupBy(_._1._2).valuesIterator.map { group =>
      group.map(_._2).sum * entropy(group)
    }.sum
    math.max(0.0, entropy(rows) - after)
