/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.master.event;

import org.bushe.swing.event.EventServiceExistsException;
import org.bushe.swing.event.EventServiceLocator;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.master.GlobalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Characterization tests for the event bus behind {@link GlobalContext#getEventService()}.
 * They pin down the behaviour DrFTPD relies on so that the bus implementation can be
 * replaced (issue #601) without changing semantics.
 */
public class EventServiceCharacterizationTest {

    private final List<Object> _registered = new ArrayList<>();

    @BeforeAll
    static void wireBus() {
        try {
            // GlobalContext.getGlobalContext() does this in production
            EventServiceLocator.setEventService(EventServiceLocator.SERVICE_NAME_EVENT_BUS, GlobalContext.getEventService());
        } catch (EventServiceExistsException ignored) {
        }
        assertSame(GlobalContext.getEventService(), EventServiceLocator.getEventBusService());
    }

    @AfterEach
    void unregister() {
        for (Object o : _registered) {
            AnnotationProcessor.unprocess(o);
        }
        _registered.clear();
    }

    private <T> T register(T subscriber) {
        AnnotationProcessor.process(subscriber);
        _registered.add(subscriber);
        return subscriber;
    }

    /**
     * Waits until every event queued so far with publishAsync has been dispatched.
     */
    private static void drainAsync() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        Object barrierListener = new Object() {
            @EventSubscriber
            public void onBarrier(Barrier b) {
                latch.countDown();
            }
        };
        AnnotationProcessor.process(barrierListener);
        try {
            GlobalContext.getEventService().publishAsync(new Barrier());
            assertTrue(latch.await(10, TimeUnit.SECONDS), "async dispatcher did not drain");
        } finally {
            AnnotationProcessor.unprocess(barrierListener);
        }
    }

    @Test
    public void syncPublishRunsOnCallerThread() {
        Recorder r = register(new Recorder());
        BaseEvent e = new BaseEvent("x");
        GlobalContext.getEventService().publish(e);
        assertEquals(List.of(e), r.base);
        assertEquals(List.of(Thread.currentThread()), r.baseThreads);
    }

    @Test
    public void subscriberOfSuperclassReceivesSubclassEvents() {
        Recorder r = register(new Recorder());
        SubEvent e = new SubEvent("sub");
        GlobalContext.getEventService().publish(e);
        assertEquals(List.of(e), r.base, "base-type subscriber gets subclass event");
        assertEquals(List.of(e), r.sub, "exact-type subscriber gets the event");
    }

    @Test
    public void subscriberOfSubclassDoesNotReceiveSuperclassEvents() {
        Recorder r = register(new Recorder());
        BaseEvent e = new BaseEvent("base");
        GlobalContext.getEventService().publish(e);
        assertEquals(List.of(e), r.base);
        assertTrue(r.sub.isEmpty());
    }

    @Test
    public void subscriberOfInterfaceReceivesImplementingEvents() {
        Recorder r = register(new Recorder());
        SubEvent e = new SubEvent("sub");
        GlobalContext.getEventService().publish(e);
        assertEquals(List.of(e), r.marked);
        GlobalContext.getEventService().publish(new BaseEvent("plain"));
        assertEquals(List.of(e), r.marked);
    }

    @Test
    public void realDrftpdEventHierarchyIsDelivered() {
        List<Object> got = new CopyOnWriteArrayList<>();
        register(new Object() {
            @EventSubscriber
            public void onEvent(Event e) {
                got.add(e);
            }
        });
        MessageEvent m = new MessageEvent("TEST", "hello");
        GlobalContext.getEventService().publish(m);
        assertEquals(List.of(m), got);
    }

    @Test
    public void unprocessStopsDelivery() {
        Recorder r = register(new Recorder());
        GlobalContext.getEventService().publish(new BaseEvent("1"));
        AnnotationProcessor.unprocess(r);
        GlobalContext.getEventService().publish(new BaseEvent("2"));
        assertEquals(1, r.base.size());
    }

    @Test
    public void processingTwiceDeliversOnce() {
        Recorder r = register(new Recorder());
        AnnotationProcessor.process(r);
        GlobalContext.getEventService().publish(new BaseEvent("once"));
        assertEquals(1, r.base.size());
        AnnotationProcessor.unprocess(r);
        GlobalContext.getEventService().publish(new BaseEvent("gone"));
        assertEquals(1, r.base.size(), "a single unprocess removes the subscription");
    }

    @Test
    public void twoInstancesOfSameClassBothReceive() {
        Recorder a = register(new Recorder());
        Recorder b = register(new Recorder());
        GlobalContext.getEventService().publish(new BaseEvent("both"));
        assertEquals(1, a.base.size());
        assertEquals(1, b.base.size());
    }

    @Test
    public void exceptionInSyncSubscriberIsIsolated() {
        Recorder before = register(new Recorder());
        register(new Thrower());
        Recorder after = register(new Recorder());
        assertDoesNotThrow(() -> GlobalContext.getEventService().publish(new BaseEvent("boom")));
        assertEquals(1, before.base.size());
        assertEquals(1, after.base.size());
    }

    @Test
    public void exceptionInAsyncSubscriberDoesNotKillDispatcher() throws InterruptedException {
        register(new Thrower());
        Recorder r = register(new Recorder());
        GlobalContext.getEventService().publishAsync(new BaseEvent("boom1"));
        GlobalContext.getEventService().publishAsync(new BaseEvent("boom2"));
        drainAsync();
        assertEquals(2, r.base.size());
    }

    @Test
    public void publishAsyncDeliversInOrderOnOneThreadOneAtATime() throws InterruptedException {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new CopyOnWriteArrayList<>();
        register(new Object() {
            @EventSubscriber
            public void onNumbered(NumberedEvent e) throws InterruptedException {
                int now = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(now, Math::max);
                if (e.n % 50 == 0) {
                    Thread.sleep(5);
                }
                order.add(e.n);
                threads.add(Thread.currentThread());
                inFlight.decrementAndGet();
            }
        });
        int count = 500;
        for (int i = 0; i < count; i++) {
            GlobalContext.getEventService().publishAsync(new NumberedEvent(i));
        }
        drainAsync();
        assertEquals(count, order.size());
        for (int i = 0; i < count; i++) {
            assertEquals(i, order.get(i));
        }
        assertEquals(1, maxInFlight.get(), "async events are dispatched one at a time");
        assertEquals(1, threads.stream().distinct().count(), "a single dispatcher thread");
        assertNotSame(Thread.currentThread(), threads.get(0));
        assertEquals("AsyncEventHandler", threads.get(0).getName());
        assertEquals(0, GlobalContext.getEventService().getQueueSize());
    }

    @Test
    public void publishAsyncFromSeveralProducersIsSerialised() throws InterruptedException {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        AtomicInteger seen = new AtomicInteger();
        register(new Object() {
            @EventSubscriber
            public void onNumbered(NumberedEvent e) {
                int now = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(now, Math::max);
                seen.incrementAndGet();
                inFlight.decrementAndGet();
            }
        });
        List<Thread> producers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            Thread th = new Thread(() -> {
                for (int i = 0; i < 200; i++) {
                    GlobalContext.getEventService().publishAsync(new NumberedEvent(i));
                }
            });
            producers.add(th);
            th.start();
        }
        for (Thread th : producers) {
            th.join();
        }
        drainAsync();
        assertEquals(800, seen.get());
        assertEquals(1, maxInFlight.get());
    }

    @Test
    public void asyncEventPublishedFromAsyncSubscriberIsQueuedAfter() throws InterruptedException {
        List<String> order = new CopyOnWriteArrayList<>();
        register(new Object() {
            @EventSubscriber
            public void onBase(BaseEvent e) {
                order.add(e.name);
                if (e.name.equals("first")) {
                    GlobalContext.getEventService().publishAsync(new BaseEvent("nested"));
                }
            }
        });
        GlobalContext.getEventService().publishAsync(new BaseEvent("first"));
        GlobalContext.getEventService().publishAsync(new BaseEvent("second"));
        drainAsync();
        drainAsync();
        assertEquals(List.of("first", "second", "nested"), order);
    }

    @Test
    public void subscriberMayUnprocessItselfDuringDispatch() {
        List<String> got = new CopyOnWriteArrayList<>();
        Object self = new Object() {
            @EventSubscriber
            public void onBase(BaseEvent e) {
                got.add(e.name);
                AnnotationProcessor.unprocess(this);
            }
        };
        register(self);
        Recorder other = register(new Recorder());
        GlobalContext.getEventService().publish(new BaseEvent("1"));
        GlobalContext.getEventService().publish(new BaseEvent("2"));
        assertEquals(List.of("1"), got);
        assertEquals(2, other.base.size());
    }

    @Test
    public void inheritedSubscriberMethodsAreProcessed() {
        ChildRecorder c = register(new ChildRecorder());
        GlobalContext.getEventService().publish(new BaseEvent("inh"));
        assertEquals(1, c.base.size());
    }

    @Test
    public void busHoldsSubscribersWeakly() throws InterruptedException {
        AtomicInteger hits = new AtomicInteger();
        Counter c = new Counter(hits);
        AnnotationProcessor.process(c);
        GlobalContext.getEventService().publish(new BaseEvent("alive"));
        assertEquals(1, hits.get());
        WeakReference<Counter> ref = new WeakReference<>(c);
        //noinspection UnusedAssignment
        c = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (ref.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(ref.get(), "the bus must not keep an otherwise unreachable subscriber alive");
        GlobalContext.getEventService().publish(new BaseEvent("dead"));
        assertEquals(1, hits.get());
    }

    /**
     * Subscribers of the same event class run in subscription order. The order between
     * subscribers of different classes in the hierarchy is not specified (the old bus
     * walked a hash map of classes), so nothing may rely on it.
     */
    @Test
    public void sameTypeSubscribersRunInSubscriptionOrder() {
        List<String> order = new CopyOnWriteArrayList<>();
        Named a = register(new Named("a", order));
        register(new Named("b", order));
        register(new Named("c", order));
        GlobalContext.getEventService().publish(new BaseEvent("1"));
        assertEquals(List.of("a", "b", "c"), order);
        order.clear();
        AnnotationProcessor.unprocess(a);
        AnnotationProcessor.process(a);
        GlobalContext.getEventService().publish(new BaseEvent("2"));
        assertEquals(List.of("b", "c", "a"), order);
    }

    @Test
    public void nonPublicSubscriberMethodsAreIgnored() {
        NonPublic np = register(new NonPublic());
        GlobalContext.getEventService().publish(new SubEvent("np"));
        assertTrue(np.got.isEmpty());
    }

    @Test
    public void publishingNullIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> GlobalContext.getEventService().publish(null));
    }

    @Test
    public void subscriberMethodWithWrongArityIsRejected() {
        assertThrows(RuntimeException.class, () -> AnnotationProcessor.process(new Object() {
            @EventSubscriber
            public void two(BaseEvent a, SubEvent b) {
            }
        }));
    }

    @Test
    public void unprocessOfUnknownObjectIsHarmless() {
        assertDoesNotThrow(() -> AnnotationProcessor.unprocess(new Object()));
    }

    // ----- fixtures -----

    public interface Marker {
    }

    public static class BaseEvent {
        final String name;

        BaseEvent(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static class SubEvent extends BaseEvent implements Marker {
        SubEvent(String name) {
            super(name);
        }
    }

    public static class NumberedEvent {
        final int n;

        NumberedEvent(int n) {
            this.n = n;
        }
    }

    public static class Barrier {
    }

    public static class Recorder {
        final List<BaseEvent> base = new CopyOnWriteArrayList<>();
        final List<Thread> baseThreads = new CopyOnWriteArrayList<>();
        final List<SubEvent> sub = new CopyOnWriteArrayList<>();
        final List<Marker> marked = new CopyOnWriteArrayList<>();

        @EventSubscriber
        public void onBase(BaseEvent e) {
            base.add(e);
            baseThreads.add(Thread.currentThread());
        }

        @EventSubscriber
        public void onSub(SubEvent e) {
            sub.add(e);
        }

        @EventSubscriber
        public void onMarker(Marker e) {
            marked.add(e);
        }
    }

    public static class ChildRecorder extends Recorder {
    }

    public static class Named {
        private final String _name;
        private final List<String> _out;

        Named(String name, List<String> out) {
            _name = name;
            _out = out;
        }

        @EventSubscriber
        public void onBase(BaseEvent e) {
            _out.add(_name);
        }
    }

    public static class NonPublic {
        final List<Object> got = new CopyOnWriteArrayList<>();

        @EventSubscriber
        private void onBase(BaseEvent e) {
            got.add(e);
        }

        @EventSubscriber
        protected void onSub(SubEvent e) {
            got.add(e);
        }
    }

    public static class Thrower {
        @EventSubscriber
        public void onBase(BaseEvent e) {
            throw new IllegalStateException("expected test exception from subscriber");
        }
    }

    public static class Counter {
        private final AtomicInteger _hits;

        Counter(AtomicInteger hits) {
            _hits = hits;
        }

        @EventSubscriber
        public void onBase(BaseEvent e) {
            _hits.incrementAndGet();
        }
    }
}
