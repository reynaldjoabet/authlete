package services

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*

import com.nimbusds.jose.jwk.{JWK, JWKSet, RSAKey}
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import config.ConfigReaders.CommaSeparatedSet
import config.JwtConfig
import munit.CatsEffectSuite
import org.http4s.{HttpApp, Response, Status}
import org.http4s.client.Client
import org.http4s.implicits.*

/**
  * A `kid` the cache does not know may make the provider fetch the JWKS, but at most once per
  * `MinRefreshInterval`.
  *
  * The `kid` is chosen by whoever sends the token, before its signature can be checked, so each
  * test here counts the fetches the IdP actually sees. Time is virtual (`TestControl`): stepping
  * past the interval is a `sleep` that takes no real time.
  */
class JwksProviderSpec extends CatsEffectSuite {

  private def key(kid: String): RSAKey = RSAKeyGenerator(2048).keyID(kid).generate().toPublicJWK

  private val k1 = key("k1")
  private val k2 = key("k2")

  private val config = JwtConfig(
    jwksUri = uri"https://idp.example.com/jwks",
    expectedIssuer = "https://idp.example.com",
    expectedAudiences = CommaSeparatedSet(Set("authlete")),
    jwksTtl = 10.minutes,
    jwksMaxStale = 60.minutes
  )

  private val afterInterval = JwksProvider.MinRefreshInterval + 1.second

  /**
    * An IdP that serves `published` (or fails while `down` is set) and counts every request.
    */
  private final case class Idp(
      published: Ref[IO, List[RSAKey]],
      down: Ref[IO, Boolean],
      fetches: Ref[IO, Int]
  ) {

    val client: Client[IO] = Client.fromHttpApp(HttpApp[IO] { _ =>
      fetches.update(_ + 1) *> down.get.flatMap {
        case true  => IO.pure(Response[IO](Status.ServiceUnavailable))
        case false =>
          published.get.map(keys =>
            Response[IO](Status.Ok).withEntity(JWKSet(keys.map(k => k: JWK).asJava).toString)
          )
      }
    })

  }

  private def withProvider[A](f: (Idp, JwksProvider) => IO[A]): IO[A] =
    for {
      idp <- (Ref.of[IO, List[RSAKey]](List(k1)), Ref.of[IO, Boolean](false), Ref.of[IO, Int](0))
               .mapN(Idp.apply)
      a <- JwksProvider.resource(config, idp.client).use(provider => f(idp, provider))
    } yield a

  /**
    * What `JwtVerifier` does for a token's `kid`: look it up, and on a miss refresh once and look
    * again.
    */
  private def lookUp(provider: JwksProvider, kid: String): IO[Option[RSAKey]] =
    provider.getKey(kid).flatMap {
      case found @ Some(_) => IO.pure(found)
      case None            => provider.refreshForUnknownKid *> provider.getKey(kid)
    }

  private def run[A](program: IO[A]): IO[A] = TestControl.executeEmbed(program)

  test("100 tokens with invented kids at once cost the IdP one fetch") {
    run(withProvider { (idp, provider) =>
      for {
        _       <- provider.getKey("k1")
        _       <- IO.sleep(afterInterval)
        found   <- (1 to 100).toList.parTraverse(i => lookUp(provider, s"invented-$i"))
        fetches <- idp.fetches.get
      } yield (found.flatten, fetches)
    }).map(result => assertEquals(result, (Nil, 2)))
  }

  test("invented kids one after another within the interval cost nothing more") {
    run(withProvider { (idp, provider) =>
      for {
        _       <- provider.getKey("k1")
        _       <- IO.sleep(afterInterval)
        _       <- (1 to 20).toList.traverse_(i => lookUp(provider, s"invented-$i") *> IO.sleep(1.second))
        fetches <- idp.fetches.get
      } yield fetches
    }).map(fetches => assertEquals(fetches, 2))
  }

  test("a key the IdP has rotated in is found by one refresh") {
    run(withProvider { (idp, provider) =>
      for {
        _       <- provider.getKey("k1")
        _       <- idp.published.set(List(k1, k2))
        _       <- IO.sleep(afterInterval)
        found   <- lookUp(provider, "k2")
        fetches <- idp.fetches.get
      } yield (found.map(_.getKeyID), fetches)
    }).map(result => assertEquals(result, (Some("k2"), 2)))
  }

  test("a failed refresh for an unknown kid keeps the current keys, and is not retried by every request") {
    run(withProvider { (idp, provider) =>
      for {
        _       <- provider.getKey("k1")
        _       <- idp.down.set(true)
        _       <- IO.sleep(afterInterval)
        unknown <- (1 to 50).toList.parTraverse(i => lookUp(provider, s"invented-$i"))
        known   <- provider.getKey("k1")
        fetches <- idp.fetches.get
      } yield (unknown.flatten, known.map(_.getKeyID), fetches)
    }).map(result => assertEquals(result, (Nil, Some("k1"), 2)))
  }

  test("keys past jwks-max-stale are never served, even when no fetch is due") {
    run(withProvider { (idp, provider) =>
      for {
        _      <- provider.getKey("k1")
        _      <- idp.down.set(true)
        _      <- IO.sleep(config.jwksTtl + config.jwksMaxStale + 1.minute)
        result <- provider.getKey("k1").attempt
      } yield result.isLeft
    }).map(refused => assert(refused, "stale keys were served past jwks-max-stale"))
  }

}
