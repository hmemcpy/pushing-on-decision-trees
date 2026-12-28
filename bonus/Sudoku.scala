import cats.~>
import cats.free.Free
import Decisions.unfoldProgram

/** The same loop as Akinator, with zero, one or many answers to each question. */
object Sudoku:
  opaque type Board = String
  private val digits = "123456789"

  private val peers = Vector.tabulate(81) { i =>
    def box(n: Int) = (n / 27, n % 9 / 3)
    (0 until 81).filter(j => i != j &&
      (i / 9 == j / 9 || i % 9 == j % 9 || box(i) == box(j)))
  }

  def parse(input: String): Either[String, Board] =
    val cells = input.filterNot(_.isWhitespace).replace('0', '.')
    if cells.length != 81 || !cells.forall(c => c == '.' || digits.contains(c)) then
      Left("Expected 81 digits, with . or 0 for blanks.")
    else if cells.indices.exists(i => cells(i) != '.' && peers(i).exists(j => cells(i) == cells(j))) then
      Left("Repeated digit in a row, column or box.")
    else Right(cells)

  enum Question[A]:
    case Pick(vertex: Int, candidates: String) extends Question[Char]

  // The graph supplies the constraints. The interpreter decides how to try alternatives.
  private def colourings(palette: String, neighbours: Int => Seq[Int], initial: String): LazyList[String] =
    def step(state: String): Free[Question, Either[String, String]] =
      val open = state.indices.iterator.filter(i => state(i) == '.')
      def legal(i: Int) = palette.filterNot(c => neighbours(i).exists(j => state(j) == c))
      open.map(i => (i, legal(i))).minByOption(_._2.length) match
        case None => Free.pure(Right(state))
        case Some((i, cs)) =>
          Free.liftF[Question, Char](Question.Pick(i, cs)).map(c => Left(state.updated(i, c)))

    unfoldProgram(initial)(step).foldMap(search)

  val search = new (Question ~> LazyList):
    def apply[A](q: Question[A]): LazyList[A] = q match
      case Question.Pick(_, ds) => LazyList.from(ds)

  def solutions(board: Board): LazyList[Board] =
    colourings(digits, peers, board)

  def show(input: String): Unit = parse(input) match
    case Left(msg) => println(s"Invalid puzzle. $msg")
    case Right(board) => solutions(board).take(2).toList match
      case Nil => println("No solution.")
      case first :: rest =>
        println(if rest.isEmpty then "Unique solution." else "Multiple solutions. Showing the first.")
        println(first.grouped(9).mkString("\n"))

  def check(): Unit =
    // Brazil, Bolivia, Paraguay and Argentina each border all three others.
    def borders(i: Int) = (0 until 4).filterNot(_ == i)
    assert(colourings("RGB", borders, "....").isEmpty)
    assert(colourings("RGBY", borders, "....").toSet == "RGBY".permutations.toSet)

    def read(s: String) = parse(s).fold(sys.error, identity)
    val puzzle = read("53..7....6..195....98....6.8...6...34..8.3..17...2...6.6....28....419..5....8..79")
    val solved = read("534678912672195348198342567859761423426853791713924856961537284287419635345286179")
    assert(solutions(puzzle).toList == List(solved))
    // The first guesses lead to dead ends before we find this solution.
    val hard = read("1....7.9..3..2...8..96..5....53..9...1..8...26....4...3......1..4......7..7...3..")
    val answer = read("162857493534129678789643521475312986913586742628794135356478219241935867897261354")
    assert(solutions(hard).toList == List(answer))
    assert(solutions(solved).toList == List(solved))
    assert(solutions(read("12345678.........9" + "." * 63)).isEmpty)
    val two = List(3, 4, 30, 31).foldLeft(solved)((b, i) => b.updated(i, '.'))
    val answers = solutions(two).toList
    assert(answers.distinct.size == 2 && answers.size == 2 && answers.contains(solved))
    assert(solutions(read("0" * 81)).take(2).distinct.size == 2)
    assert(parse("11" + "." * 79).isLeft && parse("1" + "." * 9 + "1" + "." * 70).isLeft)
    assert(parse("1" + "." * 8 + "1" + "." * 71).isLeft)
    assert(parse("." * 80).isLeft && parse("." * 80 + "x").isLeft)
    println("Bonus: 24 map colourings. Invalid, impossible, unique and multiple-solution Sudoku puzzles passed.")
