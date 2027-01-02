package http.routes

import scala.concurrent.duration.*

import cats.effect.IO

import config.{AuthleteConfig, Secret}
import http.ResponseUtil
import munit.CatsEffectSuite
import org.http4s.{Header, Method, Request, Status}
import org.http4s.implicits.*
import org.typelevel.ci.*
import services.AuthleteApi
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.BackendStub

class DpopNonceSpec extends CatsEffectSuite {

  private val config = AuthleteConfig(5.seconds, "123", Secret("test"), "https://example.org/api")

  private def api(action: String, content: String) = {
    val backend = BackendStub[IO](new CatsMonadAsyncError[IO]).whenAnyRequest.thenRespondAdjust(
      s"""{"action":"$action","responseContent":"$content","dpopNonce":"next-123"}"""
    )
    AuthleteApi[IO](config, backend)
  }

  test("token challenges preserve the nonce and OAuth error") {
    val routes = new TokenRoutes(config, api("BAD_REQUEST", "use_dpop_nonce")).routes
    routes.orNotFound
      .run(Request[IO](Method.POST, uri"/token").withEntity("grant_type=x"))
      .flatMap { r =>
        assertEquals(r.status, Status.BadRequest)
        assertEquals(r.headers.get(ci"DPoP-Nonce").map(_.head.value), Some("next-123"))
        r.bodyText.compile.string.assertEquals("use_dpop_nonce")
      }
  }

  test("PAR success rotates the nonce") {
    val routes = new PushedAuthorizationRoutes(config, api("CREATED", "{}")).routes
    routes.orNotFound.run(Request[IO](Method.POST, uri"/par").withEntity("client_id=x")).map { r =>
      assertEquals(r.status, Status.Created)
      assertEquals(r.headers.get(ci"DPoP-Nonce").map(_.head.value), Some("next-123"))
    }
  }

  test("UserInfo returns the nonce alongside the challenge") {
    val routes  = new UserInfoRoutes(config, api("UNAUTHORIZED", "DPoP")).routes
    val request = Request[IO](Method.GET, uri"/userinfo").putHeaders(
      Header.Raw(ci"Authorization", "DPoP test"),
      Header.Raw(ci"DPoP", "signed.proof.jwt")
    )
    routes.orNotFound.run(request).map { r =>
      assertEquals(r.status, Status.Unauthorized)
      assertEquals(r.headers.get(ci"WWW-Authenticate").map(_.head.value), Some("DPoP"))
      assertEquals(r.headers.get(ci"DPoP-Nonce").map(_.head.value), Some("next-123"))
    }
  }

  test("UserInfo rejects missing or duplicate proofs before calling Authlete") {
    val routes  = new UserInfoRoutes(config, api("UNAUTHORIZED", "DPoP")).routes.orNotFound
    val request =
      Request[IO](Method.GET, uri"/userinfo").putHeaders(Header.Raw(ci"Authorization", "DPoP test"))
    val duplicate = request.withHeaders(
      org.http4s.Headers(
        Header.Raw(ci"Authorization", "DPoP test"),
        Header.Raw(ci"DPoP", "one"),
        Header.Raw(ci"DPoP", "two")
      )
    )
    for {
      missing  <- routes.run(request)
      multiple <- routes.run(duplicate)
    } yield {
      assertEquals(missing.status, Status.BadRequest)
      assertEquals(multiple.status, Status.BadRequest)
    }
  }

  test("invalid upstream nonce values never become headers") {
    List("", "a b", "a\r\nb", "é", "\\", "\"").foreach { value =>
      val r = ResponseUtil.withDpopNonce(org.http4s.Response[IO](), Some(value))
      assertEquals(r.status, Status.InternalServerError)
      assert(r.headers.get(ci"DPoP-Nonce").isEmpty)
    }
  }

}
