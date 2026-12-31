package ru.trett.rss.server.controllers

import cats.effect.IO
import org.http4s.AuthedRoutes
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.dsl.io.*
import ru.trett.rss.server.models.User
import ru.trett.rss.server.services.FeedService

object FeedController:

    private object FilterQueryParamMatcher
        extends OptionalQueryParamDecoderMatcher[String]("filter")

    private object ChannelQueryParamMatcher
        extends OptionalQueryParamDecoderMatcher[Long]("channel")

    def routes(feedService: FeedService): AuthedRoutes[User, IO] =
        AuthedRoutes.of {
            case req @ POST -> Root / "api" / "feeds" / "read" as user =>
                for {
                    markRequest <- req.req.as[List[String]]
                    result <- feedService.markAsRead(markRequest, user)
                    response <- Ok(s"Feed marked as read: $result")
                } yield response

            case POST -> Root / "api" / "feeds" / "read" / "all" :? FilterQueryParamMatcher(
                    filter
                ) +& ChannelQueryParamMatcher(channelId) as user =>
                for {
                    result <- feedService.markAllAsRead(
                        user,
                        filter.contains("important"),
                        channelId
                    )
                    response <- Ok(s"Feeds marked as read: $result")
                } yield response

            case GET -> Root / "api" / "feeds" / "channel" / LongVar(
                    channelId
                ) / "unread" :? FilterQueryParamMatcher(filter) as user =>
                for {
                    count <- feedService.getUnreadCount(
                        channelId,
                        user,
                        filter.contains("important")
                    )
                    response <- Ok(count)
                } yield response

            case GET -> Root / "api" / "feeds" / "unread" / "total" :? FilterQueryParamMatcher(
                    filter
                ) as user =>
                for {
                    count <- feedService.getTotalUnreadCount(user, filter.contains("important"))
                    response <- Ok(count)
                } yield response
        }
