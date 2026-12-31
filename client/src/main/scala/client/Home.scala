package client

import be.doeraene.webcomponents.ui5.configkeys.*
import be.doeraene.webcomponents.ui5.{Button, *}
import client.NetworkUtils.*
import com.raquo.laminar.api.L.*
import io.circe.Decoder
import io.circe.generic.semiauto.*
import io.circe.syntax.*
import ru.trett.rss.models.{ChannelData, FeedItemData}

import java.time.format.DateTimeFormatter
import java.time.{LocalDateTime, ZoneOffset}
import scala.language.implicitConversions
import scala.util.{Failure, Success, Try}

object Home:

    val refreshFeedsBus: EventBus[Int] = new EventBus
    val markAllAsReadBus: EventBus[Unit] = new EventBus
    val refreshUnreadCountBus: EventBus[Unit] = new EventBus
    private val pageLimit = 20
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private val model = AppState.model
    import model.*

    given Decoder[FeedItemData] = deriveDecoder
    given Decoder[ChannelData] = deriveDecoder
    given Conversion[LocalDateTime, String] with {
        def apply(date: LocalDateTime): String = dateTimeFormatter.format(date)
    }

    private val itemClickObserver = Observer[Try[List[String]]] {
        case Success(ids) =>
            feedVar.update { feeds =>
                feeds.map { feed =>
                    if (ids.contains(feed.link)) feed.copy(isRead = true) else feed
                }
            }
            EventBus.emit(refreshUnreadCountBus -> ())
        case Failure(err) => handleError(err)
    }

    private val activeFilterGeneration: Var[Long] = Var(0L)

    private def bindFeeds(
        stream: EventStream[Try[FeedItemList]],
        generation: Long,
        page: Int,
        owner: Owner
    ): Unit =
        val data = stream.collectSuccess.filter(_ => generation == activeFilterGeneration.now())
        val errors = stream.collectFailure.filter(_ => generation == activeFilterGeneration.now())
        data.addObserver(Observer[FeedItemList] { items =>
            if page == 1 then feedVar.set(items)
            else feedVar.update(xs => (xs ++: items).distinctBy(_.link))
            hasMoreVar.set(items.size == pageLimit)
        })(owner)
        errors.addObserver(errorObserver)(owner)

    private def bindUnreadCount(
        stream: EventStream[Try[Int]],
        generation: Long,
        owner: Owner
    ): Unit =
        val data = stream.collectSuccess.filter(_ => generation == activeFilterGeneration.now())
        val errors = stream.collectFailure.filter(_ => generation == activeFilterGeneration.now())
        data.addObserver(unreadCountVar.writer)(owner)
        errors.addObserver(errorObserver)(owner)

    def render: Element =
        div(
            cls := "main-content",
            div(
                onMountBind(_ =>
                    feedFilterSignal.changes --> { _ =>
                        activeFilterGeneration.update(_ + 1)
                        feedVar.set(Nil)
                        hasMoreVar.set(true)
                        EventBus.emit(refreshFeedsBus -> 1, refreshUnreadCountBus -> ())
                    }
                ),
                onMountBind(ctx =>
                    refreshFeedsBus --> { page =>
                        bindFeeds(
                            getChannelsAndFeedsRequest(page),
                            activeFilterGeneration.now(),
                            page,
                            ctx.owner
                        )
                    }
                ),
                div(
                    onMountBind(ctx =>
                        markAllAsReadBus --> { _ =>
                            val link = feedVar.now().map(_.link)
                            if (link.nonEmpty) {
                                val response = updateFeedRequest(link)
                                response.addObserver(itemClickObserver)(ctx.owner)
                            }
                        }
                    )
                ),
                div(
                    onMountBind(ctx =>
                        refreshUnreadCountBus --> { _ =>
                            bindUnreadCount(
                                getUnreadCountRequest(),
                                activeFilterGeneration.now(),
                                ctx.owner
                            )
                        }
                    )
                )
            ),
            feeds(),
            div(
                display.flex,
                justifyContent.center,
                marginTop.px := 20,
                marginBottom.px := 20,
                Button(
                    _.design := ButtonDesign.Transparent,
                    _.icon := IconName.download,
                    "More News",
                    onClick.mapTo(
                        (feedVar.now().size + pageLimit - 1) / pageLimit + 1
                    ) --> Home.refreshFeedsBus,
                    hidden <-- feedSignal.combineWith(hasMoreSignal).map { case (feeds, hasMore) =>
                        feeds.isEmpty || !hasMore
                    }
                )
            )
        )

    private def feeds(): Element =
        val gen = activeFilterGeneration.now()
        val stream = getChannelsAndFeedsRequest(1)
        val unreadCountResponse = getUnreadCountRequest()
        UList(
            onMountCallback { ctx =>
                bindFeeds(stream, gen, 1, ctx.owner)
                bindUnreadCount(unreadCountResponse, gen, ctx.owner)
            },
            _.noDataText := "Nothing to read",
            children <-- feedSignal.split(_.link)(renderItem)
        )

    private def renderItem(
        id: String,
        item: FeedItemData,
        itemSignal: Signal[FeedItemData]
    ): HtmlElement = div(
        Card(
            styleAttr <-- itemSignal.map(x =>
                if (x.highlighted)
                    "--sapTile_Background: var(--reader-highlight);"
                else
                    ""
            ),
            _.slots.header := div(
                cls := "feed-card-header",
                div(
                    cls := "feed-card-header-text",
                    a(
                        cls := "feed-card-title",
                        href <-- itemSignal.map(_.link),
                        target := "_blank",
                        rel := "noopener noreferrer",
                        child.text <-- itemSignal.map(_.title)
                    ),
                    div(cls := "feed-card-subtitle", child.text <-- itemSignal.map(_.channelTitle))
                ),
                button(
                    tpe := "button",
                    cls := "feed-mark-read-btn",
                    cls("is-read") <-- itemSignal.map(_.isRead),
                    title <-- itemSignal.map(x => if x.isRead then "Read" else "Mark as read"),
                    aria.label <-- itemSignal.map(x => if x.isRead then "Read" else "Mark as read"),
                    Icon(
                        cls := "feed-mark-read-icon",
                        _.name <-- itemSignal.map(x =>
                            if x.isRead then IconName.complete else IconName.pending
                        )
                    ),
                    onClick
                        .mapTo(List(item.link))
                        .flatMapStream(updateFeedRequest) --> itemClickObserver
                )
            ),
            div(
                cls := "feed-card-body",
                dataAttr("feed-link") := item.link,
                dataAttr("seen") <-- itemSignal.map(_.isRead.toString),
                div(
                    cls := "feed-content",
                    child <-- itemSignal
                        .map(x => (x.description, x.imageUrl))
                        .distinct
                        .map { case (description, imageUrl) =>
                            div(
                                cls := "feed-body",
                                imageUrl.fold(emptyNode)(url =>
                                    img(cls := "feed-image", src := url, alt := "")
                                ),
                                div(
                                    cls := "feed-text",
                                    unsafeParseToHtmlFragment(description, imageUrl)
                                )
                            )
                        },
                    div(
                        cls := "feed-footer",
                        Text(
                            cls := "feed-date",
                            item.pubDate
                                .atZoneSameInstant(ZoneOffset.UTC)
                                .toLocalDateTime
                                .convert
                        )
                    )
                )
            )
        )
    )

    private def filterNews: Boolean = settingsSignal.now().exists(_.filterNews)

    private def importantOnly: Boolean =
        feedFilterSignal.now() == FeedFilter.Important || filterNews

    /** Query parameters describing the sidebar selection, shared by feed and unread requests. */
    private def filterParams: String =
        val important = if importantOnly then "&filter=important" else ""
        val channel = feedFilterSignal.now() match
            case FeedFilter.Channel(id, _) => s"&channel=$id"
            case _                         => ""
        important + channel

    private def getChannelsAndFeedsRequest(page: Int): EventStream[Try[FeedItemList]] =
        FetchStream
            .withDecoder(responseDecoder[FeedItemList])
            .get(s"/api/channels/feeds?page=${page}&limit=${pageLimit}${filterParams}")
            .mapSuccess(_.get)

    private def updateFeedRequest(links: List[String]): EventStream[Try[List[String]]] =
        val seen =
            feedSignal.now().filter(feed => links.contains(feed.link)).filter(!_.isRead)
        if (seen.isEmpty) EventStream.empty
        else
            FetchStream
                .withDecoder(responseDecoder[String])
                .post(
                    "/api/feeds/read",
                    _.body(links.asJson.toString),
                    _.headers(JSON_ACCEPT, JSON_CONTENT_TYPE)
                )
                .mapSuccess(_ => seen.map(_.link))

    private def getUnreadCountRequest(): EventStream[Try[Int]] =
        val filterParam = if importantOnly then "?filter=important" else ""
        val url = feedFilterSignal.now() match
            case FeedFilter.Channel(id, _) => s"/api/feeds/channel/$id/unread$filterParam"
            case _                         => s"/api/feeds/unread/total$filterParam"
        FetchStream
            .withDecoder(responseDecoder[Int])
            .get(url)
            .mapSuccess(_.get)
