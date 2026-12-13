package org.springframework.web.servlet.mvc.method.annotation;

import com.cosine.stock.adapter.web.workbench.ResearchTspController;
import com.cosine.stock.app.ai.research.ResearchSessionExe;
import com.cosine.stock.app.ai.research.ResearchSessionRegistry;
import com.cosine.stock.app.user.executor.UserContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResearchTspControllerWireTest {

    @Test
    void controllerReplaysRealSessionEventsAfterCursorAndEmitsCurrentTerminal() throws Exception {
        ResearchSessionRegistry.SessionEvents buffer = new ResearchSessionRegistry.SessionEvents();
        buffer.append("text", Map.of("content", "old"));
        buffer.append("tool_result", Map.of("name", "get_stock_quote"));
        buffer.append("error", Map.of("message", "model failed", "turn", 2));

        ResearchSessionExe sessions = mock(ResearchSessionExe.class);
        when(sessions.events("s1")).thenReturn(buffer);
        UserContextResolver users = mock(UserContextResolver.class);
        when(users.currentUserId()).thenReturn(7L);
        ResearchTspController controller = new ResearchTspController(sessions, users);

        SseEmitter emitter = controller.events("s1", "1");
        StringBuilder wire = new StringBuilder();
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        emitter.initialize(new ResponseBodyEmitter.Handler() {
            @Override
            public void send(Object data, MediaType mediaType) {
                wire.append(data);
            }

            @Override
            public void send(Set<ResponseBodyEmitter.DataWithMediaType> items) {
                items.forEach(item -> wire.append(item.getData()));
            }

            @Override
            public void complete() {
                completed.countDown();
            }

            @Override
            public void completeWithError(Throwable t) {
                failure.set(t);
                completed.countDown();
            }

            @Override
            public void onTimeout(Runnable callback) {
            }

            @Override
            public void onError(Consumer<Throwable> callback) {
            }

            @Override
            public void onCompletion(Runnable callback) {
            }
        });

        assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get()).isNull();
        assertThat(wire).contains("id:2\n", "event:tool_result\n", "id:3\n", "event:error\n")
                .doesNotContain("id:1\n", "\"content\":\"old\"")
                .contains("\"message\":\"model failed\"");
    }
}
