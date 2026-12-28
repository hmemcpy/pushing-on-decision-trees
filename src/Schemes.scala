import cats.{Applicative, Eval, Functor, Traverse}
import cats.data.EitherT
import cats.free.Cofree
import cats.syntax.all.*
import higherkindness.droste.{Algebra, Coalgebra, CoalgebraM, Embed, Project, scheme}

/** Stack-safe recursion schemes built on Droste and Cats Eval. */
object Schemes:

  def hylo[F[_]: Traverse, S, B](seed: S)(step: Coalgebra[F, S])(
      alg: Algebra[F, B]
  ): B =
    val run = scheme.hyloM(alg.lift[Eval], step.lift[Eval])
    run(seed).value

  def cata[F[_]: Traverse, T, B](tree: T)(alg: Algebra[F, B])
      (using p: Project[F, T]): B =
    hylo(tree)(p.coalgebra)(alg)

  def ana[F[_]: Traverse, S, T](seed: S)(step: Coalgebra[F, S])
      (using e: Embed[F, T]): T =
    hylo(seed)(step)(e.algebra)

  // --- Cached Cofree annotations ---

  def annotateLayer[F[_]: Functor, M](alg: Algebra[F, M]): Algebra[F, Cofree[F, M]] =
    Algebra(layer => Cofree(alg(layer.map(_.head)), Eval.now(layer)))

  def annotate[F[_]: Traverse, T, M](tree: T)(alg: Algebra[F, M])
      (using Project[F, T]): Cofree[F, M] =
    cata(tree)(annotateLayer(alg))

  given cachedProject[F[_], M]: Project[F, Cofree[F, M]] with
    def coalgebra = Coalgebra(_.tail.value)

  // Stick to the same summary algebra for construction and edits: the type M
  // alone can't enforce that two embeddings give a cached head the same meaning.
  def cachedEmbed[F[_]: Functor, M](alg: Algebra[F, M]): Embed[F, Cofree[F, M]] =
    new Embed[F, Cofree[F, M]]:
      def algebra = annotateLayer(alg)

  // --- Selective top-down edits with structural sharing ---

  /** One step of a tree edit.
    *
    * - Keep stops and reuses the current subtree as-is.
    * - Replace swaps in a new layer unconditionally.
    * - Descend pairs each existing child with optional remaining work, rebuilding
    *   this layer only if at least one visited child actually changes.
    */
  enum Edit[F[_], T, R]:
    case Keep()
    case Replace(layer: F[T])
    case Descend(children: F[(T, Option[R])])

  given traverseEdit[F[_]: Traverse, T]: Traverse[[R] =>> Edit[F, T, R]] with
    // Only a Some inside Descend is a recursive slot.
    private val kids = Traverse[F].compose[[R] =>> (T, R)].compose[Option]

    def traverse[G[_]: Applicative, A, B](e: Edit[F, T, A])(f: A => G[B]): G[Edit[F, T, B]] =
      e match
        case Edit.Keep() => Applicative[G].pure(Edit.Keep())
        case Edit.Replace(layer) => Applicative[G].pure(Edit.Replace(layer))
        case Edit.Descend(cs) => kids.traverse(cs)(f).map(Edit.Descend(_))

    def foldLeft[A, B](e: Edit[F, T, A], z: B)(f: (B, A) => B): B = e match
      case Edit.Descend(cs) => kids.foldLeft(cs, z)(f)
      case _ => z

    def foldRight[A, B](e: Edit[F, T, A], z: Eval[B])(f: (A, Eval[B]) => Eval[B]): Eval[B] = e match
      case Edit.Descend(cs) => kids.foldRight(cs, z)(f)
      case _ => z

  def edit[F[_]: Traverse, T, S, E](root: T, initial: S)(
      plan: (T, S) => Either[E, Edit[F, T, S]]
  )(using embed: Embed[F, T]): Either[E, T] =
    type Check[A] = EitherT[Eval, E, A]
    type Seed = (T, S)
    type Layer[R] = Edit[F, T, R]

    val step = CoalgebraM[Check, Layer, Seed] { (node, state) =>
      EitherT.fromEither[Eval](plan(node, state)).map {
        case Edit.Keep() => Edit.Keep()
        case Edit.Replace(layer) => Edit.Replace(layer)
        case Edit.Descend(cs) =>
          Edit.Descend(cs.map((old, next) => (old, next.map(s => (old, s)))))
      }
    }

    // Outer None means we skipped the child; Some(None) means we visited it with no change.
    val join = Algebra[Layer, Option[T]] {
      case Edit.Keep() => None
      case Edit.Replace(layer) => Some(embed.algebra(layer))
      case Edit.Descend(cs) =>
        Option.when(cs.exists(_._2.flatten.isDefined)) {
          embed.algebra(cs.map((old, change) => change.flatten.getOrElse(old)))
        }
    }

    val result = scheme.hyloM(join.lift[Check], step).apply((root, initial))
    result.value.value.map(_.getOrElse(root))
