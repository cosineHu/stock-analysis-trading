package com.cosine.stock.infrastructure.provider.fuyao;

import java.time.Duration;

/** 退避等待抽象（可注入：测试记录时长、不真睡）。 */
@FunctionalInterface
public interface Sleeper {

    void sleep(Duration duration) throws InterruptedException;

    static Sleeper threadSleep() {
        return Thread::sleep;
    }
}
