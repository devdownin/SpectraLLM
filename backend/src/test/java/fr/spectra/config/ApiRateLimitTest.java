package fr.spectra.config;

import fr.spectra.controller.ArticleCommentController;
import fr.spectra.controller.GlobalExceptionHandler;
import fr.spectra.persistence.ArticleCommentEntity;
import fr.spectra.service.ArticleCommentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiRateLimitTest {

    @Test
    void tokenBucket_exhaustsBurst_refillsOverClock_andIsolatesBuckets() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ApiRateLimiter limiter = new ApiRateLimiter(true, Map.of(
                ApiRateLimiter.Bucket.QUERY, new ApiRateLimiter.BucketConfig(60, 2),
                ApiRateLimiter.Bucket.INGEST, new ApiRateLimiter.BucketConfig(60, 1)
        ), clock::get, meters);

        // 2 burst calls succeed
        limiter.acquire(ApiRateLimiter.Bucket.QUERY);
        limiter.acquire(ApiRateLimiter.Bucket.QUERY);

        // 3rd call throws RateLimitExceededException with Retry-After >= 1s
        assertThatThrownBy(() -> limiter.acquire(ApiRateLimiter.Bucket.QUERY))
                .isInstanceOf(RateLimitExceededException.class)
                .satisfies(ex -> {
                    RateLimitExceededException rle = (RateLimitExceededException) ex;
                    assertThat(rle.bucket()).isEqualTo("query");
                    assertThat(rle.retryAfterSeconds()).isGreaterThanOrEqualTo(1L);
                });
        assertThat(meters.counter("spectra.api.rate_limit.rejected", "bucket", "query").count()).isEqualTo(1.0);

        // Independent INGEST bucket still has its token
        limiter.acquire(ApiRateLimiter.Bucket.INGEST);

        // Advance clock by 1 second (60/min = 1 token/sec) -> QUERY succeeds again
        clock.addAndGet(1_000_000_000L);
        limiter.acquire(ApiRateLimiter.Bucket.QUERY);
    }

    @Test
    void disabledOrZeroLimit_neverThrottles() {
        AtomicLong clock = new AtomicLong(0L);
        ApiRateLimiter disabled = new ApiRateLimiter(false, Map.of(
                ApiRateLimiter.Bucket.QUERY, new ApiRateLimiter.BucketConfig(1, 1)
        ), clock::get, null);
        for (int i = 0; i < 10; i++) disabled.acquire(ApiRateLimiter.Bucket.QUERY);

        ApiRateLimiter zeroLimit = new ApiRateLimiter(true, Map.of(
                ApiRateLimiter.Bucket.QUERY, new ApiRateLimiter.BucketConfig(0, 1)
        ), clock::get, null);
        for (int i = 0; i < 10; i++) zeroLimit.acquire(ApiRateLimiter.Bucket.QUERY);
    }

    @Test
    void filter_throttlesExpensivePostRoutes_andSkipsGetAndOptions() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        ApiRateLimiter limiter = new ApiRateLimiter(true, Map.of(
                ApiRateLimiter.Bucket.QUERY, new ApiRateLimiter.BucketConfig(60, 1),
                ApiRateLimiter.Bucket.DATASET, new ApiRateLimiter.BucketConfig(60, 1),
                ApiRateLimiter.Bucket.INGEST, new ApiRateLimiter.BucketConfig(60, 1)
        ), clock::get, new SimpleMeterRegistry());
        ApiRateLimitFilter filter = new ApiRateLimitFilter(limiter);
        FilterChain chain = mock(FilterChain.class);

        // 1st POST /api/query allowed
        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/query");
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(req1, res1, chain);
        assertThat(res1.getStatus()).isEqualTo(200);

        // 2nd POST /api/query/stream shares QUERY bucket -> 429 + Retry-After + problem+json
        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/query/stream");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, chain);
        assertThat(res2.getStatus()).isEqualTo(429);
        assertThat(res2.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(res2.getContentType()).contains("application/problem+json");
        assertThat(res2.getContentAsString()).contains("\"status\":429").contains("\"bucket\":\"query\"");

        // GET and OPTIONS are never throttled
        MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/api/query/feedback/stats");
        MockHttpServletResponse getRes = new MockHttpServletResponse();
        filter.doFilter(getReq, getRes, chain);
        assertThat(getRes.getStatus()).isEqualTo(200);

        MockHttpServletRequest optReq = new MockHttpServletRequest("OPTIONS", "/api/query");
        MockHttpServletResponse optRes = new MockHttpServletResponse();
        filter.doFilter(optReq, optRes, chain);
        assertThat(optRes.getStatus()).isEqualTo(200);

        // DATASET & INGEST have independent buckets
        MockHttpServletRequest ds1 = new MockHttpServletRequest("POST", "/api/dataset/generate");
        MockHttpServletResponse dsRes1 = new MockHttpServletResponse();
        filter.doFilter(ds1, dsRes1, chain);
        assertThat(dsRes1.getStatus()).isEqualTo(200);

        MockHttpServletRequest ds2 = new MockHttpServletRequest("POST", "/api/dataset/dpo/generate");
        MockHttpServletResponse dsRes2 = new MockHttpServletResponse();
        filter.doFilter(ds2, dsRes2, chain);
        assertThat(dsRes2.getStatus()).isEqualTo(429);

        MockHttpServletRequest ing1 = new MockHttpServletRequest("POST", "/api/ingest/url");
        MockHttpServletResponse ingRes1 = new MockHttpServletResponse();
        filter.doFilter(ing1, ingRes1, chain);
        assertThat(ingRes1.getStatus()).isEqualTo(200);

        MockHttpServletRequest ing2 = new MockHttpServletRequest("POST", "/api/ingest");
        MockHttpServletResponse ingRes2 = new MockHttpServletResponse();
        filter.doFilter(ing2, ingRes2, chain);
        assertThat(ingRes2.getStatus()).isEqualTo(429);

        verify(chain, times(5)).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void aiComments_throttledOnlyWhenGenerateIsTrue_andHandlerReturns429() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        ApiRateLimiter limiter = new ApiRateLimiter(true, Map.of(
                ApiRateLimiter.Bucket.AI_COMMENTS, new ApiRateLimiter.BucketConfig(60, 1)
        ), clock::get, null);

        ArticleCommentService commentService = mock(ArticleCommentService.class);
        ArticleCommentEntity dummy = mock(ArticleCommentEntity.class);
        when(dummy.getId()).thenReturn(1L);
        when(dummy.getDocumentSha256()).thenReturn("sha1");
        when(dummy.getContent()).thenReturn("hello");
        when(dummy.getAuthor()).thenReturn("ui");
        when(dummy.getCommentType()).thenReturn(ArticleCommentEntity.CommentType.HUMAN);
        when(dummy.getRating()).thenReturn(ArticleCommentEntity.Rating.NONE);
        when(dummy.getCreatedAt()).thenReturn(java.time.Instant.now());
        when(dummy.getUpdatedAt()).thenReturn(java.time.Instant.now());
        when(commentService.addHumanComment(anyString(), anyString(), anyString())).thenReturn(dummy);
        when(commentService.generateAiComment(anyString(), anyString(), anyString())).thenReturn(dummy);

        ArticleCommentController controller = new ArticleCommentController(commentService, "./data/dataset");
        // Wire package-private setter via reflection or same-package? Set via Spring ReflectionTestUtils
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "rateLimiter", limiter);

        // 1st AI comment succeeds
        var r1 = controller.addComment("sha1", new ArticleCommentController.CommentRequest("prompt", true), "ui");
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 2nd AI comment throws RateLimitExceededException
        assertThatThrownBy(() -> controller.addComment("sha1", new ArticleCommentController.CommentRequest("prompt2", true), "ui"))
                .isInstanceOf(RateLimitExceededException.class);

        // Human comment (generate=false) is NOT throttled even while AI bucket is exhausted
        var human = controller.addComment("sha1", new ArticleCommentController.CommentRequest("note humaine", false), "ui");
        assertThat(human.getStatusCode()).isEqualTo(HttpStatus.OK);

        // GlobalExceptionHandler maps RateLimitExceededException -> 429 + Retry-After
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ProblemDetail> problem = handler.handleRateLimitExceeded(
                new RateLimitExceededException("ai-comments", 2500L, "Trop de requêtes"));
        assertThat(problem.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(problem.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("3");
        assertThat(problem.getBody()).isNotNull();
        assertThat(problem.getBody().getProperties()).containsEntry("bucket", "ai-comments");
    }

    @Test
    void encodedOrMatrixPaths_useTheSameBucketAsThePlainPath() {
        for (String uri : new String[]{"/api/query", "/api/query/", "/api/%71uery", "/api/query;x=1", "/%61pi/query/stream"}) {
            assertThat(ApiRateLimitFilter.resolveBucket(uri)).as(uri).isEqualTo(ApiRateLimiter.Bucket.QUERY);
        }
        assertThat(ApiRateLimitFilter.resolveBucket("/api/%69ngest/url")).isEqualTo(ApiRateLimiter.Bucket.INGEST);
        assertThat(ApiRateLimitFilter.resolveBucket("/api/query/feedback")).isNull();
        assertThat(ApiRateLimitFilter.resolveBucket("/api/queryx")).isNull();
    }
}
