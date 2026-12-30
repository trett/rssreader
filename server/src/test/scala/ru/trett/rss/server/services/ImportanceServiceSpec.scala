package ru.trett.rss.server.services

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory
import ru.trett.rss.server.models.{Feed, User}

import java.time.OffsetDateTime

class ImportanceServiceSpec extends AnyFunSuite with Matchers:

    private given LoggerFactory[IO] = Slf4jFactory.create[IO]

    private val apiKey = "sk-or-v1-test-key"

    private def mkUser(
        key: Option[String] = Some(apiKey),
        keywordRules: List[String] = Nil,
        bannedCategories: List[String] = Nil
    ): User =
        User(
            id = "user-1",
            name = "Test User",
            email = "test@example.com",
            settings = User.Settings(
                openRouterApiKey = key,
                keywordRules = keywordRules,
                bannedCategories = bannedCategories
            )
        )

    private def mkFeed(
        id: Int,
        channelId: Long = 1L,
        title: String = "News Item",
        description: String = "Some description",
        categories: List[String] = Nil
    ): Feed =
        Feed(
            link = s"https://example.com/item-$id",
            userId = "user-1",
            channelId = channelId,
            title = title,
            description = description,
            pubDate = Some(OffsetDateTime.now()),
            isRead = false,
            categories = categories
        )

    private def openRouterResponse(content: String): Response[IO] =
        Response[IO](Status.Ok).withEntity(
            Json.obj(
                "id" -> "gen-123".asJson,
                "choices" -> Json.arr(
                    Json.obj(
                        "message" -> Json
                            .obj("role" -> "assistant".asJson, "content" -> content.asJson)
                    )
                )
            )
        )

    test(
        "calls OpenRouter chat completions endpoint with Bearer auth and latest Gemini Flash Lite model"
    ) {
        val capturedRef = Ref.unsafe[IO, Option[(Request[IO], Json)]](None)
        val client = Client.fromHttpApp[IO](HttpApp[IO] { req =>
            for
                body <- req.as[Json]
                _ <- capturedRef.set(Some((req, body)))
            yield openRouterResponse("yes\nno")
        })
        val service = ImportanceService(client)
        val feeds = List(
            mkFeed(1, title = "Critical Security Advisory"),
            mkFeed(2, title = "Minor UI Tweak")
        )

        val scored = service.score(mkUser(), Set.empty, feeds).unsafeRunSync()

        val (req, body) = capturedRef.get.unsafeRunSync().get
        req.method shouldBe Method.POST
        req.uri.renderString shouldBe ImportanceService.OpenRouterEndpoint
        req.headers.get[Authorization] shouldBe Some(
            Authorization(Credentials.Token(AuthScheme.Bearer, apiKey))
        )
        body.hcursor.get[String]("model") shouldBe Right("google/gemini-3.5-flash-lite")
        val messages = body.hcursor.downField("messages").as[List[Json]].toOption.get
        messages should have size 1
        messages.head.hcursor.get[String]("role") shouldBe Right("user")
        messages.head.hcursor.get[String]("content").toOption.get should include(
            "Critical Security Advisory"
        )

        scored.map(f => (f.link, f.important, f.isRead)) shouldBe List(
            ("https://example.com/item-1", true, false),
            ("https://example.com/item-2", false, true)
        )
    }

    test("pre-decides highlighted channels and keyword rules without calling OpenRouter for them") {
        val capturedBodies = Ref.unsafe[IO, List[Json]](Nil)
        val client = Client.fromHttpApp[IO](HttpApp[IO] { req =>
            req.as[Json].flatTap(b => capturedBodies.update(_ :+ b)).as(openRouterResponse("no"))
        })
        val service = ImportanceService(client)
        val feeds = List(
            mkFeed(1, channelId = 99L, title = "Highlighted item"),
            mkFeed(2, channelId = 1L, title = "Scala 4 release"),
            mkFeed(3, channelId = 1L, title = "Regular item")
        )

        val scored = service
            .score(mkUser(keywordRules = List("scala")), Set(99L), feeds)
            .unsafeRunSync()

        val bodies = capturedBodies.get.unsafeRunSync()
        bodies should have size 1
        val prompt =
            bodies.head.hcursor.downField("messages").downArray.get[String]("content").toOption.get
        prompt should include("Regular item")
        (prompt should not).include("Highlighted item")
        (prompt should not).include("Scala 4 release")

        scored.map(f => (f.link, f.important, f.isRead)) shouldBe List(
            ("https://example.com/item-1", true, false),
            ("https://example.com/item-2", true, false),
            ("https://example.com/item-3", false, true)
        )
    }

    test("skips OpenRouter when openRouterApiKey is not configured") {
        val called = Ref.unsafe[IO, Boolean](false)
        val client = Client.fromHttpApp[IO](HttpApp[IO] { _ =>
            called.set(true).as(openRouterResponse("yes"))
        })
        val service = ImportanceService(client)
        val feeds = List(
            mkFeed(1, channelId = 99L, title = "Highlighted"),
            mkFeed(2, channelId = 1L, title = "Unclassified")
        )

        val scored = service.score(mkUser(key = None), Set(99L), feeds).unsafeRunSync()

        called.get.unsafeRunSync() shouldBe false
        scored.map(f => (f.link, f.important, f.isRead)) shouldBe List(
            ("https://example.com/item-1", true, false),
            ("https://example.com/item-2", false, false)
        )
    }

    test("overrides yes to not-important when feed has a banned category") {
        val client = Client.fromHttpApp[IO](HttpApp[IO](_ => IO.pure(openRouterResponse("yes"))))
        val service = ImportanceService(client)
        val feeds = List(mkFeed(1, title = "Big Match", categories = List("Sports")))

        val scored = service
            .score(mkUser(bannedCategories = List("sports")), Set.empty, feeds)
            .unsafeRunSync()

        scored.head.important shouldBe false
        scored.head.isRead shouldBe true
    }

    test("defaults batch to not-important when OpenRouter returns mismatched answer count") {
        val client = Client.fromHttpApp[IO](HttpApp[IO](_ => IO.pure(openRouterResponse("yes"))))
        val service = ImportanceService(client)
        val feeds = List(mkFeed(1), mkFeed(2))

        val scored = service.score(mkUser(), Set.empty, feeds).unsafeRunSync()

        scored.map(f => (f.important, f.isRead)) shouldBe List((false, true), (false, true))
    }

    test("retries on 502 from OpenRouter and succeeds") {
        val attempts = Ref.unsafe[IO, Int](0)
        val client = Client.fromHttpApp[IO](HttpApp[IO] { _ =>
            attempts.modify(n => (n + 1, n + 1)).map {
                case 1 => Response[IO](Status.BadGateway)
                case _ => openRouterResponse("yes")
            }
        })
        val service = ImportanceService(client)

        val scored = service.score(mkUser(), Set.empty, List(mkFeed(1))).unsafeRunSync()

        attempts.get.unsafeRunSync() shouldBe 2
        scored.head.important shouldBe true
        scored.head.isRead shouldBe false
    }

    test("does not retry on 401 and defaults batch to not-important") {
        val attempts = Ref.unsafe[IO, Int](0)
        val client = Client.fromHttpApp[IO](HttpApp[IO] { _ =>
            attempts.update(_ + 1).as(Response[IO](Status.Unauthorized))
        })
        val service = ImportanceService(client)

        val scored = service.score(mkUser(), Set.empty, List(mkFeed(1))).unsafeRunSync()

        attempts.get.unsafeRunSync() shouldBe 1
        scored.head.important shouldBe false
        scored.head.isRead shouldBe true
    }

    test("User.Settings decoder ignores legacy geminiApiKey and decodes openRouterApiKey") {
        val legacyJson = """{"hideRead":true,"geminiApiKey":"AIza-old-key","filterNews":true}"""
        val legacy = decode[User.Settings](legacyJson)
        legacy shouldBe Right(
            User.Settings(hideRead = true, openRouterApiKey = None, filterNews = true)
        )

        val currentJson = """{"hideRead":false,"openRouterApiKey":"sk-or-v1-abc"}"""
        val current = decode[User.Settings](currentJson)
        current shouldBe Right(
            User.Settings(hideRead = false, openRouterApiKey = Some("sk-or-v1-abc"))
        )
    }
