package software.medusa.saphire.backend.api

import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Produces

/** Tells that Saphire is up, e.g. to a script waiting for it to start. */
@Controller("/healthz")
class HealthController {
  @Get @Produces(MediaType.TEXT_PLAIN) fun health(): String = "ok"
}
