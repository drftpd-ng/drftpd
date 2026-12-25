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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * DrFTPD's event bus. It replaces the org.bushe EventBus 1.4 (issue #601) and keeps its semantics:
 * <ul>
 * <li>Subscribers are the public {@link EventSubscriber} methods of objects passed to
 * {@link #subscribe(Object)} (usually through {@link AnnotationProcessor#process(Object)}). A method
 * receives every event whose class is assignable to its parameter type.</li>
 * <li>{@link #publish(Object)} delivers on the calling thread before returning.</li>
 * <li>{@link #publishAsync(Object)} queues the event; a single dispatcher thread named
 * {@value #DISPATCHER_THREAD_NAME} delivers queued events one at a time, in the order they were
 * queued. Code such as XferLog relies on this.</li>
 * <li>Subscribers of the same event class are called in subscription order. The order between
 * subscribers of different classes is not part of the contract.</li>
 * <li>An exception thrown by a subscriber is logged and does not stop delivery to the other
 * subscribers, nor reach the publisher, nor stop the dispatcher thread.</li>
 * <li>Subscriber objects are held through weak references: an object nothing else references stops
 * receiving events once it is garbage collected. {@link #unsubscribe(Object)} removes it at once.</li>
 * <li>Subscribing the same object twice does not deliver events twice.</li>
 * </ul>
 */
public final class EventService {

    public static final String DISPATCHER_THREAD_NAME = "AsyncEventHandler";

    private static final Logger logger = LogManager.getLogger(EventService.class);

    private final CopyOnWriteArrayList<Subscription> _subscriptions = new CopyOnWriteArrayList<>();

    private final LinkedBlockingQueue<Object> _eventQueue = new LinkedBlockingQueue<>();

    public EventService() {
        // Not a daemon thread, like the dispatcher of the bus this replaces
        Thread dispatcher = new Thread(new Dispatcher(), DISPATCHER_THREAD_NAME);
        dispatcher.start();
    }

    /**
     * Delivers {@code event} to every matching subscriber on the calling thread.
     *
     * @throws IllegalArgumentException if {@code event} is null
     */
    public void publish(Object event) {
        if (event == null) {
            throw new IllegalArgumentException("Cannot publish null event.");
        }
        Class<?> eventClass = event.getClass();
        for (Subscription subscription : _subscriptions) {
            if (!subscription.eventClass.isAssignableFrom(eventClass)) {
                continue;
            }
            Object target = subscription.target.get();
            if (target == null) {
                _subscriptions.remove(subscription);
                continue;
            }
            subscription.deliver(target, event);
        }
    }

    /**
     * Queues {@code event} for delivery on the dispatcher thread, after every event queued before it.
     *
     * @throws IllegalArgumentException if {@code event} is null
     */
    public void publishAsync(Object event) {
        if (event == null) {
            throw new IllegalArgumentException("Cannot publish null event.");
        }
        _eventQueue.add(event);
    }

    /**
     * @return the number of queued events not yet taken by the dispatcher thread
     */
    public int getQueueSize() {
        return _eventQueue.size();
    }

    /**
     * Subscribes every public {@link EventSubscriber} method of {@code subscriber}. Methods that are
     * already subscribed for this object are left as they are.
     *
     * @throws IllegalArgumentException if an annotated method does not take exactly one non-primitive
     *                                  parameter; nothing is subscribed in that case
     */
    public synchronized void subscribe(Object subscriber) {
        if (subscriber == null) {
            throw new IllegalArgumentException("Cannot subscribe null.");
        }
        List<Method> methods = new ArrayList<>();
        for (Method method : subscriber.getClass().getMethods()) {
            if (method.isBridge() || !method.isAnnotationPresent(EventSubscriber.class)) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 1 || params[0].isPrimitive()) {
                throw new IllegalArgumentException("@EventSubscriber method " + method
                        + " must have a single non-primitive parameter.");
            }
            methods.add(method);
        }
        _subscriptions.removeIf(s -> s.target.get() == null);
        for (Method method : methods) {
            if (isSubscribed(subscriber, method)) {
                continue;
            }
            if (!method.trySetAccessible()) {
                logger.warn("Cannot make {} accessible, calling it may fail", method);
            }
            _subscriptions.add(new Subscription(subscriber, method));
        }
    }

    /**
     * Removes every subscription of {@code subscriber}. Harmless if it has none.
     */
    public synchronized void unsubscribe(Object subscriber) {
        _subscriptions.removeIf(s -> {
            Object target = s.target.get();
            return target == null || target == subscriber;
        });
    }

    private boolean isSubscribed(Object subscriber, Method method) {
        for (Subscription s : _subscriptions) {
            if (s.target.get() == subscriber && s.method.equals(method)) {
                return true;
            }
        }
        return false;
    }

    private static final class Subscription {
        private final WeakReference<Object> target;
        private final Method method;
        private final Class<?> eventClass;

        private Subscription(Object target, Method method) {
            this.target = new WeakReference<>(target);
            this.method = method;
            this.eventClass = method.getParameterTypes()[0];
        }

        private void deliver(Object target, Object event) {
            try {
                method.invoke(target, event);
            } catch (InvocationTargetException e) {
                logger.error("Event subscriber {} failed handling {}", method, event, e.getCause());
            } catch (Exception e) {
                logger.error("Unable to call event subscriber {} for {}", method, event, e);
            }
        }
    }

    private final class Dispatcher implements Runnable {
        @Override
        public void run() {
            //noinspection InfiniteLoopStatement
            while (true) {
                Object event;
                try {
                    event = _eventQueue.take();
                } catch (InterruptedException e) {
                    // Do nothing, just loop and try again
                    continue;
                }
                try {
                    publish(event);
                } catch (Throwable t) {
                    logger.error("Unexpected error dispatching {}", event, t);
                }
            }
        }
    }
}
