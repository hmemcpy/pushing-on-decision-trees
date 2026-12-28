import cats.~>
import decisions4s.HKD
import scala.compiletime.{erasedValue, summonInline}
import scala.deriving.Mirror

/** Finite enumeration of all valid values for a type A. */
final case class Finite[A](values: Vector[A])

object Finite:
  given Finite[Boolean] = Finite(Vector(true, false))

  // Singleton enum cases only; constructors with arguments need an explicit Finite instance.
  inline def derived[A](using m: Mirror.SumOf[A]): Finite[A] =
    Finite(cases[A, m.MirroredElemTypes])

  private inline def cases[A, Ts <: Tuple]: Vector[A] =
    inline erasedValue[Ts] match
      case _: EmptyTuple => Vector.empty
      case _: (h *: t) =>
        val a = summonInline[ValueOf[h]].value
        summonInline[h <:< A](a) +: cases[A, t]

/** A flat HKD record viewed either as canonical field questions or as their answers. */
final class Schema[D[_[_]]: HKD]:
  // Path-dependent so two independently constructed schemas can't mix their selectors.
  final class Question[A] private[Schema] (field: HKD.FieldUtils[D, A]):
    def extract[F[_]](facts: D[F]): F[A] = field.extract(facts)
    override def toString: String = field.name

  val questions: D[Question] =
    HKD[D].construct[Question]([A] => (f: HKD.FieldUtils[D, A]) => new Question(f))

  /** All canonical questions in field declaration order. */
  val all: Vector[Question[?]] =
    val buf = Vector.newBuilder[Question[?]]
    HKD[D].construct[[A] =>> Unit]([A] => (f: HKD.FieldUtils[D, A]) => buf += f.extract(questions))
    buf.result()

  def reader[F[_]](facts: D[F]): Question ~> F =
    new (Question ~> F):
      def apply[A](q: Question[A]): F[A] = q.extract(facts)

  // construct hands out fresh FieldUtils each call, so we always look up the canonical Question.
  def fields[F[_]](ask: Question ~> F): D[F] =
    HKD[D].construct[F]([A] => (f: HKD.FieldUtils[D, A]) => ask(f.extract(questions)))
