import cats.~>
import decisions4s.{DecisionTable, HKD, HitPolicy, LiteralShow, OutputValue, Rule, it}
import decisions4s.exprs.UnaryTest
import Decisions.*

/** Export disjoint, read-once decision paths as Decisions4s single-hit tables. */
object Tables:

  given [A <: scala.reflect.Enum]: LiteralShow[A] = _.toString

  case class Result[A, F[_]](decision: F[A]) derives HKD

  /** Build a HitPolicy.Single table where each column holds an equality test or a wildcard. */
  def single[D[_[_]]: HKD, A: LiteralShow](schema: Schema[D], name: String)(
      paths: Vector[Path[schema.Question, A]],
      literals: D[LiteralShow]
  )(using domain: schema.Question ~> Finite) =
    type Out[F[_]] = Result[A, F]
    val rules = paths.map { path =>
      val steps = path.steps
      require(steps.map(_.question).distinct.size == steps.size, "Repeated question in a table row")
      val matching = schema.fields(new (schema.Question ~> UnaryTest):
        def apply[X](q: schema.Question[X]): UnaryTest[X] =
          steps.find(_.question == q) match
            case None => it.catchAll[X]
            case Some(step) =>
              // Recover the typed X from the finite domain without casting.
              val answer = domain(q).values.find(a => Step(q, a) == step)
                .getOrElse(throw new IllegalArgumentException(s"Invalid answer for $q"))
              it.equalsTo(answer)(using q.extract(literals))
      )
      Rule[D, Out](matching, Result[A, OutputValue](path.result))
    }
    DecisionTable[D, Out, HitPolicy.Single](rules, name, HitPolicy.Single)
