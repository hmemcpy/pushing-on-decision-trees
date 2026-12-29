import cats.{Functor, Monad, ~>}
import cats.free.{Coyoneda, Free}
import higherkindness.droste.{Algebra, Coalgebra, scheme}
import decisions4s.*
import decisions4s.exprs.UnaryTest

// First-match tables with pure field-local tests and constant outputs.
final class FirstPolicy[I[_[_]], O[_[_]]](table: DecisionTable[I, O, HitPolicy.First]):
  import table.given
  private given EvaluationContext[I] with
    def wholeInput: I[Expr] = throw new UnsupportedOperationException("FirstPolicy only supports field-local rules")
  val schema: Schema[I] = new Schema[I]
  import schema.Question
  type Result = Option[O[Value]]
  type Layer[R] = Either[Result, Coyoneda[Question, R]]
  private given Functor[Layer] =
    Functor[[R] =>> Either[Result, R]].compose[[R] =>> Coyoneda[Question, R]]

  private case class Row(tests: I[UnaryTest], rule: Rule[I, O])
  private case class State(rows: List[Row], remaining: Vector[Question[?]])
  private val initial = State(table.rules.toList.map(r => Row(r.matching, r)), schema.all)

  // Only the first surviving row can win now. Each answer also rules out
  // incompatible later rows, without changing their relative priority.
  private val step = Coalgebra[Layer, State] { state =>
    state.rows match
      case Nil => Left(None)
      case first :: _ =>
        state.remaining.find(q => q.extract(first.tests) != UnaryTest.CatchAll) match
          case None => Left(Some(first.rule.evaluateOutput()))
          case Some(q) =>
            def branch[X](key: Question[X]) = Coyoneda(key) { answer =>
              State(
                state.rows.filter(r => key.extract(r.tests).evaluate(answer)),
                state.remaining.filterNot(_ == key)
              )
            }
            Right(branch(q))
  }

  def run[F[_]: Monad](ask: Question ~> F): F[Result] =
    val interpret = Algebra[Layer, F[Result]] {
      case Left(result) => Monad[F].pure(result)
      case Right(node)  => Monad[F].flatMap(ask(node.fi))(node.k)
    }
    scheme.hylo(interpret, step).apply(initial)

  lazy val program: Free[Question, Result] = run(Free.liftK[Question])
