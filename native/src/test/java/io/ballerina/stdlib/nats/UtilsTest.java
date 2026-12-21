/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com) All Rights Reserved.
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.nats;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests the call of a handler from a thread of its own.
 */
public class UtilsTest {

    @Test
    public void testEachCallHasItsOwnThread() {
        Set<Long> threads = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            Object result = Utils.callOnNewThread(() -> {
                Assert.assertTrue(Thread.currentThread().isVirtual());
                return Thread.currentThread().threadId();
            });
            threads.add((Long) result);
        }
        Assert.assertEquals(threads.size(), 3);
        Assert.assertFalse(threads.contains(Thread.currentThread().threadId()));
        Assert.assertNull(Utils.callOnNewThread(() -> null));
    }

    @Test
    public void testWhatACallThrowsIsThrownUnchanged() {
        for (Throwable failure : new Throwable[]{new IllegalStateException(), new StackOverflowError(),
                new IOException()}) {
            Throwable thrown = Assert.expectThrows(Throwable.class, () -> Utils.callOnNewThread(() -> fail(failure)));
            Assert.assertSame(thrown, failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> Object fail(Throwable failure) throws T {
        throw (T) failure;
    }

    @Test(timeOut = 30_000)
    public void testAnInterruptWaitsForTheCall() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean handlerInterrupted = new AtomicBoolean();
        AtomicBoolean dispatcherInterrupted = new AtomicBoolean();
        AtomicReference<Object> result = new AtomicReference<>();
        Thread dispatcher = new Thread(() -> {
            result.set(Utils.callOnNewThread(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    handlerInterrupted.set(true);
                }
                return "handled";
            }));
            dispatcherInterrupted.set(Thread.currentThread().isInterrupted());
        });
        dispatcher.start();
        started.await();
        dispatcher.interrupt();
        dispatcher.join(200);
        Assert.assertTrue(dispatcher.isAlive(), "the dispatcher did not wait for the handler");
        release.countDown();
        dispatcher.join();
        Assert.assertEquals(result.get(), "handled");
        Assert.assertFalse(handlerInterrupted.get(), "the interrupt reached the handler");
        Assert.assertTrue(dispatcherInterrupted.get(), "the interrupt was lost");
    }
}
