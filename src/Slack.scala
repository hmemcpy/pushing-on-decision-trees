import cats.{Id, ~>}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import decisions4s.{DecisionTable, HKD, HitPolicy, OutputValue, Rule, it}
import decisions4s.cats.effect.*
import decisions4s.exprs.UnaryTest
import scala.language.implicitConversions

/** Six overlapping rules from the notification chart. Uncovered inputs stay undecided. */
object Slack:
  import Tables.given

  enum ThreadStatus:
    case NotAThread, Subscribed, Unsubscribed
  enum ChannelPreference:
    case Nothing, Everything, Mentions, Default
  enum GlobalPreference:
    case All, Mentions, DMs, HighlightWords, Never

  case class Facts[F[_]](
      muted: F[Boolean],
      thread: F[ThreadStatus],
      dnd: F[Boolean],
      overrideDnD: F[Boolean],
      broadcast: F[Boolean],
      suppressBroadcasts: F[Boolean],
      threadsEverything: F[Boolean],
      channel: F[ChannelPreference],
      global: F[GlobalPreference]
  ) derives HKD

  case class Notification[F[_]](send: F[Boolean]) derives HKD

  val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
  val send = Notification[OutputValue](true)
  val suppress = Notification[OutputValue](false)

  val mutedChannel = Rule[Facts, Notification](
    any.copy(muted = it.isTrue, thread = !it.equalsTo(ThreadStatus.Subscribed)), suppress)
  val doNotDisturb = Rule[Facts, Notification](
    any.copy(dnd = it.isTrue, overrideDnD = it.isFalse), suppress)
  val suppressedBroadcast = Rule[Facts, Notification](
    any.copy(broadcast = it.isTrue, suppressBroadcasts = it.isTrue), suppress)

  val subscribedThread = Rule[Facts, Notification](
    any.copy(thread = it.equalsTo(ThreadStatus.Subscribed), threadsEverything = it.isTrue,
      channel = !it.equalsTo(ChannelPreference.Nothing)), send)
  val everything = Rule[Facts, Notification](
    any.copy(thread = it.equalsTo(ThreadStatus.NotAThread),
      channel = it.equalsTo(ChannelPreference.Everything)), send)
  val globallyDisabled = Rule[Facts, Notification](
    any.copy(thread = it.equalsTo(ThreadStatus.NotAThread),
      channel = it.equalsTo(ChannelPreference.Default), global = it.equalsTo(GlobalPreference.Never)), suppress)

  val restrictions = List(mutedChannel, doNotDisturb, suppressedBroadcast)
  val threads = List(subscribedThread)
  val preferences = List(everything, globallyDisabled)
  val table = DecisionTable[Facts, Notification, HitPolicy.First](
    restrictions ++ threads ++ preferences, "Notify", HitPolicy.First)
  val policy = new FirstPolicy(table)

  def check(): Unit =
    val ordinary = Facts[Id](false, ThreadStatus.NotAThread, false, false, false, false,
      false, ChannelPreference.Everything, GlobalPreference.All)
    val examples = List(
      ordinary.copy[Id](muted = true) -> Some(false),
      ordinary.copy[Id](dnd = true) -> Some(false),
      ordinary.copy[Id](broadcast = true, suppressBroadcasts = true) -> Some(false),
      ordinary -> Some(true),
      ordinary.copy[Id](channel = ChannelPreference.Default, global = GlobalPreference.Never) -> Some(false),
      ordinary.copy[Id](muted = true, thread = ThreadStatus.Subscribed, dnd = true,
        overrideDnD = true, threadsEverything = true) -> Some(true),
      ordinary.copy[Id](channel = ChannelPreference.Mentions) -> None)
    for (facts, expected) <- examples do
      assert(table.evaluateFirst(facts).output.map(_.send) == expected)

    // A workspace opts out of all broadcasts, even in Everything channels.
    val noBroadcasts = Rule[Facts, Notification](any.copy(broadcast = it.isTrue), suppress)
    val revised = new FirstPolicy(table.copy(rules = (restrictions :+ noBroadcasts) ++ threads ++ preferences))
    val announcement = ordinary.copy[Id](broadcast = true)
    assert(policy.run(policy.schema.reader[Id](announcement)).exists(_.send))
    assert(revised.run(revised.schema.reader[Id](announcement)).exists(!_.send))

    val flags = List(false, true)
    var native, direct, replayed = 0
    val outcomes = for
      m <- flags; t <- ThreadStatus.values.toList; d <- flags; o <- flags
      b <- flags; s <- flags; e <- flags
      c <- ChannelPreference.values.toList; g <- GlobalPreference.values.toList
    yield
      val facts = Facts[Id](m, t, d, o, b, s, e, c, g)
      val expected = table.evaluateFirst(facts).output
      val read = policy.schema.reader[Id](facts)
      assert(policy.run(read) == expected && policy.program.foldMap(read) == expected)

      def logged(record: String => Unit) = new (policy.schema.Question ~> IO):
        def apply[A](q: policy.schema.Question[A]): IO[A] = IO {
          record(q.toString)
          q.extract(facts)
        }
      val inputs = policy.schema.fields(logged(_ => native += 1))
      assert(table.evaluateFirstF(inputs).unsafeRunSync().output == expected)
      val directPath = List.newBuilder[String]
      val freePath = List.newBuilder[String]
      assert(policy.run(logged(directPath += _)).unsafeRunSync() == expected)
      assert(policy.program.foldMap(logged(freePath += _)).unsafeRunSync() == expected)
      val path = directPath.result()
      val replay = freePath.result()
      assert(path == replay && path.distinct == path)
      if facts == ordinary then println(s"Ordinary message: ${path.mkString(" -> ")}")
      direct += path.size
      replayed += replay.size
      expected.map(_.send)

    println(s"Slack rules: ${outcomes.size} inputs, ${outcomes.count(_.contains(true))} send, " +
      s"${outcomes.count(_.contains(false))} suppress, ${outcomes.count(_.isEmpty)} uncovered.")
    println(s"Lookups: Decisions4s=$native Droste=$direct Free=$replayed")
