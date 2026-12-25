package http.middlewares

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}

import config.{AuthleteConfig, Secret}
import http.{given_CanEqual_Method_Method, given_CanEqual_Path_Path}
import munit.CatsEffectSuite
import org.http4s.{AuthScheme, AuthedRoutes, Credentials, Request, Status}
import org.http4s.dsl.io.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import services.AuthleteApi
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.BackendStub

/**
  * Only Authlete's `OK` lets a request through to a protected route.
  *
  * The generated client reads an `action` it does not know as `unknown_default_open_api` rather
  * than failing to decode, so the refusal of an action newer than this client is now this
  * middleware's job. Each test changes only the action Authlete answers with.
  */
class TokenValidationMiddlewareSpec extends CatsEffectSuite {

  private val config = AuthleteConfig(
    requestTimeout = 5.seconds,
    serviceId = "12345",
    serviceAccessToken = Secret("service-token"),
    baseUrl = "https://api.authlete.com/api"
  )

  private val stub = BackendStub[IO](new CatsMonadAsyncError[IO])

  private val farFuture = System.currentTimeMillis() + 1.hour.toMillis

  /**
    * Sends one request with a bearer token through the middleware, with Authlete's introspection
    * answering `introspection`, and reports the status and whether the protected route ran.
    */
  private def call(introspection: String): IO[(Status, Boolean)] =
    for {
      reached    <- Ref.of[IO, Boolean](false)
      authleteApi = AuthleteApi[IO](config, stub.whenAnyRequest.thenRespondAdjust(introspection))
      middleware <- TokenValidationMiddleware[IO](authleteApi)
      routes      = AuthedRoutes.of[TokenValidationMiddleware.ValidatedToken, IO] {
                 case GET -> Root / "protected" as _ => reached.set(true) *> Ok("in")
               }
      request = Request[IO](GET, uri"/protected")
                  .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, "access-token")))
      response <- middleware(routes).orNotFound.run(request)
      ran      <- reached.get
    } yield (response.status, ran)

  test("OK lets the request through") {
    call(s"""{"action":"OK","subject":"alice","expiresAt":$farFuture}""")
      .map(result => assertEquals(result, (Status.Ok, true)))
  }

  test("an action this client does not know is refused, and the route never runs") {
    call(s"""{"action":"ACCESS_GRANTED_ELSEWHERE","subject":"alice","expiresAt":$farFuture}""")
      .map(result => assertEquals(result, (Status.InternalServerError, false)))
  }

  test("UNAUTHORIZED is refused as an invalid token") {
    call("""{"action":"UNAUTHORIZED"}""")
      .map(result => assertEquals(result, (Status.Unauthorized, false)))
  }

}
