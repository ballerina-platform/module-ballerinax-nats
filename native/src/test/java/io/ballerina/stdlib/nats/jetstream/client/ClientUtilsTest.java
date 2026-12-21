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

package io.ballerina.stdlib.nats.jetstream.client;

import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests that the trace headers do not make a stream reject a message it would take without them.
 */
public class ClientUtilsTest {

    private static final byte[] CONTENT = "order".getBytes(StandardCharsets.UTF_8);
    private static final int MESSAGE_TOO_LARGE = 10054;
    private static final int WRONG_LAST_SEQUENCE = 10071;

    // A stream that rejects the first messages, as many as there are errors, and stores the ones after them
    private static JetStream jetStream(List<Boolean> published, Integer... errors) {
        return (JetStream) Proxy.newProxyInstance(JetStream.class.getClassLoader(), new Class<?>[]{JetStream.class},
                (proxy, method, args) -> {
                    published.add(args[1] instanceof Headers);
                    if (published.size() <= errors.length) {
                        // The answer the server sends, which is also how the client gets to the exception
                        return new PublishAck(answer("{\"error\":{\"code\":400,\"err_code\":"
                                + errors[published.size() - 1] + ",\"description\":\"rejected\"}}"));
                    }
                    return new PublishAck(answer("{\"stream\":\"orders\",\"seq\":3}"));
                });
    }

    private static NatsMessage answer(String json) {
        return new NatsMessage("answer", null, json.getBytes(StandardCharsets.UTF_8));
    }

    private static Headers headers() {
        return new Headers().put("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
    }

    @Test
    public void testMessageIsPublishedWithItsHeaders() throws Exception {
        List<Boolean> published = new ArrayList<>();
        Assert.assertEquals(ClientUtils.publish(jetStream(published), "orders", headers(), CONTENT).getSeqno(), 3);
        Assert.assertEquals(published, List.of(true));
    }

    @Test
    public void testMessageTooLargeWithItsHeadersIsPublishedWithoutThem() throws Exception {
        List<Boolean> published = new ArrayList<>();
        Assert.assertEquals(ClientUtils.publish(jetStream(published, MESSAGE_TOO_LARGE), "orders", headers(), CONTENT)
                .getSeqno(), 3);
        Assert.assertEquals(published, List.of(true, false));
    }

    @Test
    public void testMessageTooLargeOnItsOwnFails() {
        List<Boolean> published = new ArrayList<>();
        JetStreamApiException error = Assert.expectThrows(JetStreamApiException.class, () -> ClientUtils.publish(
                jetStream(published, MESSAGE_TOO_LARGE, MESSAGE_TOO_LARGE), "orders", headers(), CONTENT));
        Assert.assertEquals(error.getApiErrorCode(), MESSAGE_TOO_LARGE);
        Assert.assertEquals(published, List.of(true, false));

        published.clear();
        Assert.expectThrows(JetStreamApiException.class, () -> ClientUtils.publish(
                jetStream(published, MESSAGE_TOO_LARGE), "orders", null, CONTENT));
        Assert.assertEquals(published, List.of(false), "a message without headers was published again");
    }

    @Test
    public void testOtherErrorsAreNotTriedAgain() {
        List<Boolean> published = new ArrayList<>();
        Assert.expectThrows(JetStreamApiException.class, () -> ClientUtils.publish(
                jetStream(published, WRONG_LAST_SEQUENCE), "orders", headers(), CONTENT));
        Assert.assertEquals(published, List.of(true));
    }
}
