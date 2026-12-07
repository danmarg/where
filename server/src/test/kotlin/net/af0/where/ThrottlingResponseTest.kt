package net.af0.where

import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a client sees when DynamoDB refuses a request (e.g. at the on-demand throughput cap). */
class ThrottlingResponseTest {
    private fun dynamoError(
        errorCode: String,
        statusCode: Int = 400,
    ): DynamoDbException =
        DynamoDbException.builder()
            .message("simulated $errorCode")
            .statusCode(statusCode)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(errorCode).build())
            .build() as DynamoDbException

    private fun drainFailingWith(error: RuntimeException): MailboxStore =
        object : MailboxStore by InMemoryMailboxState() {
            override fun drain(token: String): List<JsonElement>? = throw error
        }

    private fun getStatus(store: MailboxStore): Pair<HttpStatusCode, String?> {
        var result: Pair<HttpStatusCode, String?>? = null
        testApplication {
            application { module(ServerState(mailbox = store)) }
            val response = client.get("/inbox/some-token")
            result = response.status to response.headers[HttpHeaders.RetryAfter]
        }
        return result!!
    }

    @Test
    fun `a throttled DynamoDB request returns 503 with Retry-After`() {
        for (code in listOf("ThrottlingException", "ProvisionedThroughputExceededException", "RequestLimitExceeded")) {
            val (status, retryAfter) = getStatus(drainFailingWith(dynamoError(code)))
            assertEquals(HttpStatusCode.ServiceUnavailable, status, code)
            assertEquals("30", retryAfter, code)
        }
    }

    @Test
    fun `any other DynamoDB error still returns 500 without Retry-After`() {
        val (status, retryAfter) = getStatus(drainFailingWith(dynamoError("ValidationException")))
        assertEquals(HttpStatusCode.InternalServerError, status)
        assertNull(retryAfter)
    }
}
