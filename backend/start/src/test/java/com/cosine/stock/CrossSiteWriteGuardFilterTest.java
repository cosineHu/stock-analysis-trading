package com.cosine.stock;

import com.cosine.stock.adapter.web.security.CrossSiteWriteGuardFilter;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨站写防护（M155，上游 255c2e5d4 的跨站拦截半边）：写方法 × Sec-Fetch-Site
 * cross-site → 403 + SEC-403 JSON；same-origin/same-site/none/无头放行；
 * 读方法不受影响。
 */
class CrossSiteWriteGuardFilterTest {

    private final CrossSiteWriteGuardFilter filter = new CrossSiteWriteGuardFilter();

    private MockHttpServletResponse pass(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean[] chained = {false};
        filter.doFilter(request, response, (req, res) -> chained[0] = true);
        assertThat(chained[0]).as("请求应放行到下游").isTrue();
        return response;
    }

    @Test
    void crossSiteWriteIsRejectedWithSecGuardCode() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/watchlist");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean[] chained = {false};
        filter.doFilter(request, response, (req, res) -> chained[0] = true);
        assertThat(chained[0]).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("SEC-403").contains("跨站");
    }

    @Test
    void allMutatingVerbsAreGuarded() {
        for (String method : new String[] {"PUT", "DELETE", "PATCH"}) {
            MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/x");
            request.addHeader("Sec-Fetch-Site", "cross-site");
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThatCodeBlocks(request, response);
        }
    }

    private void assertThatCodeBlocks(MockHttpServletRequest request,
                                      MockHttpServletResponse response) {
        try {
            boolean[] chained = {false};
            filter.doFilter(request, response, (req, res) -> chained[0] = true);
            assertThat(chained[0]).as("%s cross-site 须拦", request.getMethod()).isFalse();
            assertThat(response.getStatus()).isEqualTo(403);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void sameSiteFetchModesPassThrough() throws Exception {
        for (String site : new String[] {"same-origin", "same-site", "none"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/watchlist");
            request.addHeader("Sec-Fetch-Site", site);
            assertThat(pass(request).getStatus()).isEqualTo(200);
        }
        // 无头（curl / vite dev proxy 转发）→ 不干预，cookie SameSite 兜底
        assertThat(pass(new MockHttpServletRequest("POST", "/api/watchlist")).getStatus())
                .isEqualTo(200);
    }

    @Test
    void readMethodsAreNeverBlocked() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/overview");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        assertThat(pass(request).getStatus()).isEqualTo(200);
    }
}
