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

package io.ballerina.stdlib.nats.observability;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.repository.Repository;
import io.ballerina.runtime.api.types.FunctionType;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.PredefinedTypes;
import io.ballerina.runtime.api.types.RecordType;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.internal.configurable.ConfigMap;
import io.ballerina.runtime.internal.configurable.ConfigValue;
import io.ballerina.runtime.internal.configurable.VariableKey;
import io.ballerina.runtime.internal.scheduling.Strand;
import io.ballerina.runtime.internal.values.MapValue;
import io.ballerina.runtime.internal.values.ValueCreator;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.metrics.Counter;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.Metric;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.MetricRegistry;
import io.ballerina.runtime.observability.metrics.PolledGauge;
import io.ballerina.runtime.observability.metrics.Snapshot;
import io.ballerina.runtime.observability.metrics.StatisticConfig;
import io.ballerina.runtime.observability.metrics.Tag;
import io.ballerina.runtime.observability.metrics.spi.MetricProvider;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.runtime.observability.tracer.TracersStore;
import io.ballerina.runtime.observability.tracer.spi.TracerProvider;
import io.ballerina.stdlib.nats.Utils;
import io.nats.client.Connection;
import io.nats.client.Message;
import io.nats.client.api.ServerInfo;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsJetStreamMetaData;
import io.nats.client.impl.NatsMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Turns metrics and tracing on for the unit tests. The metrics are kept in memory, and the spans are those of the
 * OpenTelemetry SDK, so the tests see the parents and the links the connector gives them.
 */
public final class ObservabilityTestSupport {

    public static final String CONTEXT_KEY = "__observer_context__";
    private static final Module NATS_MODULE = new Module("ballerinax", "nats", "3");
    private static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();
    private static volatile boolean metricsFail = false;
    // Recorded and not thrown: the connector contains every failure of its observability code, assertion errors too
    private static final List<String> STRAND_WRITES = new CopyOnWriteArrayList<>();
    private static final AtomicInteger BROKEN_SPANS_ENDED = new AtomicInteger();

    static {
        // The runtime reads its configuration once, so this has to come before any other use of it
        Module observe = new Module("ballerina", "observe", "1");
        ConfigMap.setConfigurableMap(Map.of(
                new VariableKey(observe, "metricsEnabled", PredefinedTypes.TYPE_BOOLEAN, false), enabled(),
                new VariableKey(observe, "tracingEnabled", PredefinedTypes.TYPE_BOOLEAN, false), enabled()));
        DefaultMetricRegistry.setInstance(new MetricRegistry(new InMemoryMetrics()));
        SdkTracerProvider sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(SPANS))
                .build();
        TracersStore.getInstance().setTracerGenerator(new TracerProvider() {
            @Override
            public String getName() {
                return "test";
            }

            @Override
            public void init() {
            }

            @Override
            public Tracer getTracer(String serviceName) {
                return serviceName.equals("broken") ? brokenTracer() : sdk.get(serviceName);
            }

            @Override
            public ContextPropagators getPropagators() {
                return ContextPropagators.create(W3CTraceContextPropagator.getInstance());
            }
        });
    }

    // Its spans can be started and ended, and fail at everything else
    private static Tracer brokenTracer() {
        SpanBuilder builder = (SpanBuilder) Proxy.newProxyInstance(SpanBuilder.class.getClassLoader(),
                new Class<?>[]{SpanBuilder.class}, (proxy, method, args) -> method.getName().equals("startSpan")
                        ? Proxy.newProxyInstance(Span.class.getClassLoader(), new Class<?>[]{Span.class},
                                (span, spanMethod, spanArgs) -> {
                                    if (spanMethod.getName().equals("end")) {
                                        BROKEN_SPANS_ENDED.incrementAndGet();
                                        return null;
                                    }
                                    throw new IllegalStateException("the tracer fails");
                                }) : proxy);
        return name -> builder;
    }

    private static ConfigValue enabled() {
        return () -> true;
    }

    /**
     * Loads as much of the Ballerina module as the connector needs to create its errors.
     */
    public static void loadModule() {
        ValueCreator.addValueCreator(NATS_MODULE.getOrg(), NATS_MODULE.getName(), NATS_MODULE.getMajorVersion(), false,
                new ErrorValueCreator());
        Utils.setModule(environment((ObserverContext) null));
    }

    /**
     * Starts a test without metrics and spans of the tests before it.
     */
    public static void reset() {
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            metric.unregister();
        }
        SPANS.reset();
        STRAND_WRITES.clear();
        BROKEN_SPANS_ENDED.set(0);
    }

    /**
     * Makes every new metric series fail, or work again.
     */
    public static void failMetrics(boolean fail) {
        metricsFail = fail;
    }

    /**
     * A span that can be ended, but fails at everything else.
     */
    public static BSpan brokenSpan() {
        return BSpan.start("broken", "broken", true);
    }

    public static int brokenSpansEnded() {
        return BROKEN_SPANS_ENDED.get();
    }

    /**
     * Returns the keys the connector has set on a strand.
     */
    public static List<String> strandWrites() {
        return STRAND_WRITES;
    }

    /**
     * The environment of a call whose observer context cannot be read.
     */
    public static Environment brokenEnvironment() {
        return environment(() -> {
            throw new IllegalStateException("the runtime fails");
        });
    }

    public static NatsEventObserver observer(String type) {
        return new NatsEventObserver(true, type, "nats://localhost:4222", null);
    }

    /**
     * Returns the sum of the series of a metric that have all the given tags.
     */
    public static double metric(String name, String... tags) {
        double total = 0;
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (!metric.getId().getName().equals(name) || !hasTags(metric, tags)) {
                continue;
            }
            total += metric instanceof Counter counter ? counter.getValue() : ((Gauge) metric).getValue();
        }
        return total;
    }

    public static boolean hasMetric(String name, String... tags) {
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric.getId().getName().equals(name) && hasTags(metric, tags)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the tag keys of every series of every metric, by metric name.
     */
    public static Map<String, Set<Set<String>>> tagKeys() {
        Map<String, Set<Set<String>>> keys = new TreeMap<>();
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            Set<String> series = new TreeSet<>();
            metric.getId().getTags().forEach(tag -> series.add(tag.getKey()));
            keys.computeIfAbsent(metric.getId().getName(), name -> new HashSet<>()).add(series);
        }
        return keys;
    }

    public static double settled(String outcome, String reason) {
        return metric("event_total", "event.stage", "settled", "event.outcome", outcome,
                "event.outcome_reason", reason);
    }

    public static double inflight() {
        return metric("event_inprogress", "inprogress.kind", "inflight");
    }

    private static boolean hasTags(Metric metric, String... tags) {
        for (int i = 0; i < tags.length; i += 2) {
            if (!metric.getId().getTags().contains(Tag.of(tags[i], tags[i + 1]))) {
                return false;
            }
        }
        return true;
    }

    public static BSpan startSpan(String name) {
        return BSpan.start("test", name, true);
    }

    public static ObserverContext contextOf(BSpan span, ObserverContext parent) {
        ObserverContext context = new ObserverContext();
        context.setSpan(span);
        context.setParent(parent);
        return context;
    }

    public static SpanData finished(String name) {
        return SPANS.getFinishedSpanItems().stream().filter(span -> span.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no finished span " + name));
    }

    public static List<SpanData> finishedAll(String name) {
        return SPANS.getFinishedSpanItems().stream().filter(span -> span.getName().equals(name)).toList();
    }

    public static String tag(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    /**
     * A Ballerina object that only has native data.
     */
    public static BObject object() {
        Map<String, Object> nativeData = new HashMap<>();
        return (BObject) Proxy.newProxyInstance(BObject.class.getClassLoader(), new Class<?>[]{BObject.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getNativeData" -> args == null ? nativeData : nativeData.get(args[0].toString());
                    case "addNativeData" -> nativeData.put((String) args[0], args[1]);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * A message of the consumer {@code consumer} of the stream {@code stream}. Settling it runs {@code settlement}.
     */
    public static Message message(String subject, long sequence, long delivered, Headers headers,
                                  Runnable settlement) {
        byte[] data = "order".getBytes(StandardCharsets.UTF_8);
        String reply = "$JS.ACK.stream.consumer." + delivered + "." + sequence + ".7.1700000000123000000.0";
        return (Message) Proxy.newProxyInstance(Message.class.getClassLoader(), new Class<?>[]{Message.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getSubject" -> subject;
                    case "getData" -> data;
                    case "getHeaders" -> headers;
                    case "isJetStream" -> sequence > 0;
                    case "metaData" -> new NatsJetStreamMetaData(new NatsMessage(subject, reply, data) {
                        @Override
                        public boolean isJetStream() {
                            return true;
                        }
                    });
                    case "ack", "nak", "inProgress" -> {
                        settlement.run();
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * A connection to a server that accepts messages of at most {@code maxPayload} bytes.
     */
    public static Connection connection(boolean headersSupported, long maxPayload) {
        ServerInfo info = new ServerInfo("INFO {\"server_id\":\"id\",\"version\":\"2.10.0\",\"headers\":"
                + headersSupported + ",\"max_payload\":" + maxPayload + "}");
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getServerInfo" -> info;
                    case "getMaxPayload" -> maxPayload;
                    case "getConnectedUrl" -> "nats://user:secret@localhost:4222";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * The environment of a Ballerina call whose span is in the given observer context.
     */
    public static Environment environment(ObserverContext observerContext) {
        return environment(() -> observerContext);
    }

    private static Environment environment(Supplier<ObserverContext> observerContext) {
        return new Environment() {
            @Override
            public String getFunctionName() {
                return "test";
            }

            @Override
            public Parameter[] getFunctionPathParameters() {
                return new Parameter[0];
            }

            @Override
            public <T> T yieldAndRun(Supplier<T> supplier) {
                return supplier.get();
            }

            @Override
            public Runtime getRuntime() {
                return null;
            }

            @Override
            public Module getCurrentModule() {
                return NATS_MODULE;
            }

            @Override
            public int getStrandId() {
                return 0;
            }

            @Override
            public String getStrandName() {
                return null;
            }

            @Override
            public void setStrandLocal(String key, Object value) {
                STRAND_WRITES.add(key);
            }

            @Override
            public Object getStrandLocal(String key) {
                return CONTEXT_KEY.equals(key) ? observerContext.get() : null;
            }

            @Override
            public Repository getRepository() {
                return null;
            }
        };
    }

    private ObservabilityTestSupport() {
    }

    private static final class ErrorValueCreator extends ValueCreator {

        private ErrorValueCreator() {
            super(null);
        }

        @Override
        public BError createErrorValue(String typeName, BString message, BError cause, Object details) {
            return ErrorCreator.createError(message);
        }

        @Override
        public MapValue<BString, Object> createRecordValue(String typeName) {
            throw new UnsupportedOperationException(typeName);
        }

        @Override
        public BObject createObjectValue(String typeName, Strand strand, Object[] args) {
            throw new UnsupportedOperationException(typeName);
        }

        @Override
        public Type getAnonType(int typeHash, String typeShape) {
            throw new UnsupportedOperationException(typeShape);
        }

        @Override
        public RecordType getRecordType(String typeName) {
            throw new UnsupportedOperationException(typeName);
        }

        @Override
        public FunctionType getFunctionType(String functionName) {
            throw new UnsupportedOperationException(functionName);
        }
    }

    private static final class InMemoryMetrics implements MetricProvider {

        private static void failWhenAsked() {
            if (metricsFail) {
                throw new IllegalStateException("the metrics fail");
            }
        }

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public void init() {
        }

        @Override
        public Counter newCounter(MetricId id) {
            failWhenAsked();
            return new InMemoryCounter(id);
        }

        @Override
        public Gauge newGauge(MetricId id, StatisticConfig... configs) {
            failWhenAsked();
            return new InMemoryGauge(id, configs);
        }

        @Override
        public <T> PolledGauge newPolledGauge(MetricId id, T object, ToDoubleFunction<T> function) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class InMemoryCounter implements Counter {

        private final MetricId id;
        private long value;

        private InMemoryCounter(MetricId id) {
            this.id = id;
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public synchronized void increment(long amount) {
            value += amount;
        }

        @Override
        public synchronized void reset() {
            value = 0;
        }

        @Override
        public synchronized long getValue() {
            return value;
        }

        @Override
        public synchronized long getValueThenReset() {
            long previous = value;
            value = 0;
            return previous;
        }
    }

    private static final class InMemoryGauge implements Gauge {

        private final MetricId id;
        private final List<StatisticConfig> configs;
        private double value;
        private long count;

        private InMemoryGauge(MetricId id, StatisticConfig... configs) {
            this.id = id;
            this.configs = List.of(configs);
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public synchronized void increment(double amount) {
            setValue(value + amount);
        }

        @Override
        public synchronized void decrement(double amount) {
            setValue(value - amount);
        }

        @Override
        public synchronized void setValue(double newValue) {
            value = newValue;
            count++;
        }

        @Override
        public synchronized double getValue() {
            return value;
        }

        @Override
        public synchronized long getCount() {
            return count;
        }

        @Override
        public double getSum() {
            return getValue();
        }

        @Override
        public Snapshot[] getSnapshots() {
            return new Snapshot[0];
        }

        @Override
        public StatisticConfig[] getStatisticsConfig() {
            return configs.toArray(new StatisticConfig[0]);
        }
    }
}
