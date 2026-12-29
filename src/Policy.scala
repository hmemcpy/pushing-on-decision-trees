import cats.free.Free
import Decisions.{Error, Path, Step, unfoldProgram}

/** Validate every rule up front. Split the remaining paths only as answers arrive. */
object Policy:
  type Rules[Q[_], A] = Vector[Path[Q, A]]

  // At the first divergence two paths must take different arrows from the same diamond.
  // A pairwise check keeps validation independent of the unfold for these small policies.
  def checked[Q[_], A](rules: Rules[Q, A]): Either[Error, Free[Q, Option[A]]] =
    def conflict(a: Path[Q, A], b: Path[Q, A]): Option[Error] =
      a.steps.iterator.zip(b.steps.iterator).find((x, y) => x != y) match
        case Some((x, y)) => Option.when(x.question != y.question)(Error.DifferentQuestions)
        case None if a.steps.size != b.steps.size => Some(Error.PathEndsAtBranch)
        case None => Option.when(a.result != b.result)(Error.ConflictingOutcome)

    val unique = rules.distinct
    if unique.exists(r => r.steps.distinctBy(_.question).size != r.steps.size) then
      Left(Error.RepeatedQuestion)
    else
      val errors = unique.combinations(2).flatMap(pair => conflict(pair(0), pair(1)))
      errors.nextOption().toLeft(unfoldProgram(unique)(step))

  // Checked paths agree on the next question. Step keys need stable equality
  // and equal questions must have the same answer type, as with Schema selectors.
  private def step[Q[_], A](remaining: Rules[Q, A]): Free[Q, Either[Rules[Q, A], Option[A]]] =
    remaining.headOption match
      case None => Free.pure(Right(None))
      case Some(rule) => rule.steps.headOption match
        case None => Free.pure(Right(Some(rule.result)))
        case Some(first) =>
          val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
          val q = first.question
          Free.liftF(q).map(answer => Left(groups.getOrElse(Step(q, answer), Vector.empty)))
