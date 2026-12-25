package services

import cats.effect.IO

import io.circe.parser.parse
import munit.CatsEffectSuite
import org.http4s.Status
import org.typelevel.ci.CIStringSyntax

/**
  * A refused bearer token is answered with fixed text only.
  *
  * The reason a token was refused is built from the token itself (its `kid`) and from parser
  * exception messages, so it must stay in the log: in the response it would tell an attacker which
  * check to work around, and let them write into the body and the `WWW-Authenticate` header.
  */
class AuthErrorSpec extends CatsEffectSuite {

  /**
    * A reason an attacker controls: a quote to break JSON, a line break to break a header.
    */
  private val hostileReason = "unknown kid: x\", \"admin\":true\r\nSet-Cookie: s=1"

  test("an invalid token's reason reaches neither the body nor the challenge") {
    AuthError.InvalidToken(hostileReason).toResponse.flatMap { response =>
      response.as[String].map { body =>
        val challenge = response.headers.get(ci"WWW-Authenticate").map(_.head.value).getOrElse("")
        assertEquals(response.status, Status.Unauthorized)
        assert(!body.contains("admin") && !body.contains("kid"), body)
        assert(!challenge.contains("admin") && !challenge.contains("kid"), challenge)
        assertEquals(
          challenge,
          """Bearer error="invalid_token", error_description="The access token is not valid""""
        )
      }
    }
  }

  test("the body is OAuth's error JSON, and parses") {
    AuthError.InvalidToken(hostileReason).toResponse.flatMap(_.as[String]).map { body =>
      val json = parse(body).toOption.flatMap(_.asObject)
      assertEquals(json.flatMap(_("error")).flatMap(_.asString), Some("invalid_token"))
    }
  }

  test("a missing token is a 401 invalid_request") {
    AuthError.MissingBearer.toResponse.map { response =>
      assertEquals(response.status, Status.Unauthorized)
      assert(
        response.headers
          .get(ci"WWW-Authenticate")
          .exists(_.head.value.contains("""error="invalid_request"""")),
        response.headers
      )
    }
  }

  test("a missing scope is a 403 that names the scopes the route requires") {
    AuthError.InsufficientScope(Set("tickets:write", "tickets:read")).toResponse.map { response =>
      assertEquals(response.status, Status.Forbidden)
      assertEquals(
        response.headers.get(ci"WWW-Authenticate").map(_.head.value),
        Some(
          """Bearer error="insufficient_scope", error_description="The access token lacks a required scope", scope="tickets:read tickets:write""""
        )
      )
    }
  }

}
