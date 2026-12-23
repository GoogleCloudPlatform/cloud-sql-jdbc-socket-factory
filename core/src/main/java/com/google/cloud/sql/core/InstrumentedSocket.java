/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.cloud.sql.core;

import com.google.common.base.Throwables;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketOption;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link SSLSocket} wrapper that records connection open/close and lifetime metrics exactly
 * once, including via a {@link PhantomReference} {@link Tracker} if the caller drops the socket
 * without explicitly closing it.
 */
final class InstrumentedSocket extends SSLSocket {
  private static final Logger logger = LoggerFactory.getLogger(InstrumentedSocket.class);

  private final SSLSocket delegate;
  private final Tracker tracker;
  private final Bookkeeping bookkeeping;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private InputStream inputStream;
  private OutputStream outputStream;

  InstrumentedSocket(
      SSLSocket delegate,
      MetricRecorder metricRecorder,
      MetricAttributes attrs,
      long openTimeNanos,
      Tracker tracker) {
    super();
    this.delegate = delegate;
    this.tracker = tracker;
    metricRecorder.recordOpenConnection(attrs);
    this.bookkeeping = tracker.register(this, metricRecorder, attrs, openTimeNanos);
  }

  @Override
  public synchronized InputStream getInputStream() throws IOException {
    checkNotClosed();
    if (inputStream == null) {
      inputStream = new ClosingInputStream(delegate.getInputStream());
    }
    return inputStream;
  }

  @Override
  public synchronized OutputStream getOutputStream() throws IOException {
    checkNotClosed();
    if (outputStream == null) {
      outputStream = new ClosingOutputStream(delegate.getOutputStream());
    }
    return outputStream;
  }

  private void checkNotClosed() throws SocketException {
    if (closed.get()) {
      throw new SocketException("Socket is closed");
    }
  }

  @SuppressWarnings("UnsynchronizedOverridesSynchronized")
  @Override
  public void close() throws IOException {
    boolean firstClose = closed.compareAndSet(false, true);
    try {
      delegate.close();
    } finally {
      if (firstClose) {
        tracker.unregister(bookkeeping);
      }
    }
  }

  @Override
  public void connect(SocketAddress endpoint) throws IOException {
    delegate.connect(endpoint);
  }

  @Override
  public void connect(SocketAddress endpoint, int timeout) throws IOException {
    delegate.connect(endpoint, timeout);
  }

  @Override
  public void bind(SocketAddress bindpoint) throws IOException {
    delegate.bind(bindpoint);
  }

  @Override
  public InetAddress getInetAddress() {
    return delegate.getInetAddress();
  }

  @Override
  public InetAddress getLocalAddress() {
    return delegate.getLocalAddress();
  }

  @Override
  public int getPort() {
    return delegate.getPort();
  }

  @Override
  public int getLocalPort() {
    return delegate.getLocalPort();
  }

  @Override
  public SocketAddress getRemoteSocketAddress() {
    return delegate.getRemoteSocketAddress();
  }

  @Override
  public SocketAddress getLocalSocketAddress() {
    return delegate.getLocalSocketAddress();
  }

  @Override
  public SocketChannel getChannel() {
    return delegate.getChannel();
  }

  @Override
  public void setTcpNoDelay(boolean on) throws SocketException {
    delegate.setTcpNoDelay(on);
  }

  @Override
  public boolean getTcpNoDelay() throws SocketException {
    return delegate.getTcpNoDelay();
  }

  @Override
  public void setSoLinger(boolean on, int linger) throws SocketException {
    delegate.setSoLinger(on, linger);
  }

  @Override
  public int getSoLinger() throws SocketException {
    return delegate.getSoLinger();
  }

  @Override
  public void sendUrgentData(int data) throws IOException {
    delegate.sendUrgentData(data);
  }

  @Override
  public void setOOBInline(boolean on) throws SocketException {
    delegate.setOOBInline(on);
  }

  @Override
  public boolean getOOBInline() throws SocketException {
    return delegate.getOOBInline();
  }

  @Override
  public synchronized void setSoTimeout(int timeout) throws SocketException {
    delegate.setSoTimeout(timeout);
  }

  @Override
  public synchronized int getSoTimeout() throws SocketException {
    return delegate.getSoTimeout();
  }

  @Override
  public synchronized void setSendBufferSize(int size) throws SocketException {
    delegate.setSendBufferSize(size);
  }

  @Override
  public synchronized int getSendBufferSize() throws SocketException {
    return delegate.getSendBufferSize();
  }

  @Override
  public synchronized void setReceiveBufferSize(int size) throws SocketException {
    delegate.setReceiveBufferSize(size);
  }

  @Override
  public synchronized int getReceiveBufferSize() throws SocketException {
    return delegate.getReceiveBufferSize();
  }

  @Override
  public void setKeepAlive(boolean on) throws SocketException {
    delegate.setKeepAlive(on);
  }

  @Override
  public boolean getKeepAlive() throws SocketException {
    return delegate.getKeepAlive();
  }

  @Override
  public void setTrafficClass(int tc) throws SocketException {
    delegate.setTrafficClass(tc);
  }

  @Override
  public int getTrafficClass() throws SocketException {
    return delegate.getTrafficClass();
  }

  @Override
  public void setReuseAddress(boolean on) throws SocketException {
    delegate.setReuseAddress(on);
  }

  @Override
  public boolean getReuseAddress() throws SocketException {
    return delegate.getReuseAddress();
  }

  @Override
  public void shutdownInput() throws IOException {
    delegate.shutdownInput();
  }

  @Override
  public void shutdownOutput() throws IOException {
    delegate.shutdownOutput();
  }

  @Override
  public boolean isConnected() {
    return delegate.isConnected();
  }

  @Override
  public boolean isBound() {
    return delegate.isBound();
  }

  @Override
  public boolean isClosed() {
    return delegate.isClosed();
  }

  @Override
  public boolean isInputShutdown() {
    return delegate.isInputShutdown();
  }

  @Override
  public boolean isOutputShutdown() {
    return delegate.isOutputShutdown();
  }

  @Override
  public String toString() {
    return delegate.toString();
  }

  @Override
  public String[] getSupportedCipherSuites() {
    return delegate.getSupportedCipherSuites();
  }

  @Override
  public String[] getEnabledCipherSuites() {
    return delegate.getEnabledCipherSuites();
  }

  @Override
  public void setEnabledCipherSuites(String[] suites) {
    delegate.setEnabledCipherSuites(suites);
  }

  @Override
  public String[] getSupportedProtocols() {
    return delegate.getSupportedProtocols();
  }

  @Override
  public String[] getEnabledProtocols() {
    return delegate.getEnabledProtocols();
  }

  @Override
  public void setEnabledProtocols(String[] protocols) {
    delegate.setEnabledProtocols(protocols);
  }

  @Override
  public SSLSession getSession() {
    return delegate.getSession();
  }

  @Override
  public SSLSession getHandshakeSession() {
    return delegate.getHandshakeSession();
  }

  @Override
  public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {
    delegate.addHandshakeCompletedListener(listener);
  }

  @Override
  public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {
    delegate.removeHandshakeCompletedListener(listener);
  }

  @Override
  public void startHandshake() throws IOException {
    delegate.startHandshake();
  }

  @Override
  public void setUseClientMode(boolean mode) {
    delegate.setUseClientMode(mode);
  }

  @Override
  public boolean getUseClientMode() {
    return delegate.getUseClientMode();
  }

  @Override
  public void setNeedClientAuth(boolean need) {
    delegate.setNeedClientAuth(need);
  }

  @Override
  public boolean getNeedClientAuth() {
    return delegate.getNeedClientAuth();
  }

  @Override
  public void setWantClientAuth(boolean want) {
    delegate.setWantClientAuth(want);
  }

  @Override
  public boolean getWantClientAuth() {
    return delegate.getWantClientAuth();
  }

  @Override
  public void setEnableSessionCreation(boolean flag) {
    delegate.setEnableSessionCreation(flag);
  }

  @Override
  public boolean getEnableSessionCreation() {
    return delegate.getEnableSessionCreation();
  }

  @Override
  public SSLParameters getSSLParameters() {
    return delegate.getSSLParameters();
  }

  @Override
  public void setSSLParameters(SSLParameters params) {
    delegate.setSSLParameters(params);
  }

  private static final Method SET_OPTION =
      socketMethod("setOption", SocketOption.class, Object.class);
  private static final Method GET_OPTION = socketMethod("getOption", SocketOption.class);
  private static final Method SUPPORTED_OPTIONS = socketMethod("supportedOptions");
  private static final Method GET_APPLICATION_PROTOCOL = sslSocketMethod("getApplicationProtocol");
  private static final Method GET_HANDSHAKE_APPLICATION_PROTOCOL =
      sslSocketMethod("getHandshakeApplicationProtocol");
  private static final Method SET_HANDSHAKE_APPLICATION_PROTOCOL_SELECTOR =
      sslSocketMethod("setHandshakeApplicationProtocolSelector", BiFunction.class);
  private static final Method GET_HANDSHAKE_APPLICATION_PROTOCOL_SELECTOR =
      sslSocketMethod("getHandshakeApplicationProtocolSelector");

  private static Method socketMethod(String name, Class<?>... parameterTypes) {
    try {
      return Socket.class.getMethod(name, parameterTypes);
    } catch (NoSuchMethodException e) {
      return null;
    }
  }

  private static Method sslSocketMethod(String name, Class<?>... parameterTypes) {
    try {
      return SSLSocket.class.getMethod(name, parameterTypes);
    } catch (NoSuchMethodException e) {
      return null;
    }
  }

  public String getApplicationProtocol() {
    return (String) invokeUncheckedOnDelegate(GET_APPLICATION_PROTOCOL);
  }

  public String getHandshakeApplicationProtocol() {
    return (String) invokeUncheckedOnDelegate(GET_HANDSHAKE_APPLICATION_PROTOCOL);
  }

  public void setHandshakeApplicationProtocolSelector(
      BiFunction<SSLSocket, List<String>, String> selector) {
    invokeUncheckedOnDelegate(SET_HANDSHAKE_APPLICATION_PROTOCOL_SELECTOR, selector);
  }

  @SuppressWarnings("unchecked")
  public BiFunction<SSLSocket, List<String>, String> getHandshakeApplicationProtocolSelector() {
    return (BiFunction<SSLSocket, List<String>, String>)
        invokeUncheckedOnDelegate(GET_HANDSHAKE_APPLICATION_PROTOCOL_SELECTOR);
  }

  private Object invokeUncheckedOnDelegate(Method method, Object... args) {
    try {
      return invokeOnDelegate(method, args);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  public <T> Socket setOption(SocketOption<T> name, T value) throws IOException {
    invokeOnDelegate(SET_OPTION, name, value);
    return this;
  }

  @SuppressWarnings("unchecked")
  public <T> T getOption(SocketOption<T> name) throws IOException {
    return (T) invokeOnDelegate(GET_OPTION, name);
  }

  @SuppressWarnings("unchecked")
  public Set<SocketOption<?>> supportedOptions() {
    try {
      return (Set<SocketOption<?>>) invokeOnDelegate(SUPPORTED_OPTIONS);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private Object invokeOnDelegate(Method method, Object... args) throws IOException {
    if (method == null) {
      throw new UnsupportedOperationException();
    }
    try {
      return method.invoke(delegate, args);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    } catch (InvocationTargetException e) {
      Throwables.throwIfInstanceOf(e.getCause(), IOException.class);
      Throwables.throwIfUnchecked(e.getCause());
      throw new AssertionError(e.getCause());
    }
  }

  private final class ClosingInputStream extends FilterInputStream {
    ClosingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public void close() throws IOException {
      InstrumentedSocket.this.close();
    }
  }

  private final class ClosingOutputStream extends FilterOutputStream {
    ClosingOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      InstrumentedSocket.this.close();
    }
  }

  /**
   * Tracks open sockets and reaps GC'd unclosed sockets so {@code open_connections} never leaks.
   */
  static final class Tracker {
    static final long REAP_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(5);

    private final Set<Bookkeeping> open = ConcurrentHashMap.newKeySet();
    private final ReferenceQueue<Object> abandoned = new ReferenceQueue<>();

    Bookkeeping register(
        Object referent,
        MetricRecorder metricRecorder,
        MetricAttributes attrs,
        long openTimeNanos) {
      return register(
          referent,
          () -> {
            double durationSec =
                Math.max(0.0, (System.nanoTime() - openTimeNanos) / 1_000_000_000.0);
            metricRecorder.recordClosedConnection(attrs);
            metricRecorder.recordClosedConnectionCount(attrs);
            metricRecorder.recordConnectionDuration(attrs, durationSec);
          });
    }

    Bookkeeping register(Object referent, Runnable onClose) {
      Bookkeeping registered = new Bookkeeping(referent, abandoned, onClose);
      open.add(registered);
      return registered;
    }

    void cancel(Bookkeeping bookkeeping) {
      if (bookkeeping == null) {
        return;
      }
      open.remove(bookkeeping);
      bookkeeping.clear();
    }

    void unregister(Bookkeeping bookkeeping) {
      open.remove(bookkeeping);
      bookkeeping.clear();
      try {
        bookkeeping.recordClose();
      } catch (Throwable e) {
        if (e instanceof VirtualMachineError) {
          throw (VirtualMachineError) e;
        }
        logger.debug("Failed to report the close of a connection.", e);
      }
    }

    void tick() {
      try {
        Reference<?> collected;
        while ((collected = abandoned.poll()) != null) {
          Bookkeeping bookkeeping = (Bookkeeping) collected;
          open.remove(bookkeeping);
          bookkeeping.clear();
          logger.debug("A connection was garbage collected without being closed.");
          try {
            bookkeeping.recordClose();
          } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
              throw (VirtualMachineError) e;
            }
            logger.debug("Failed to report the close of an abandoned connection.", e);
          }
        }
      } catch (Throwable e) {
        if (e instanceof VirtualMachineError) {
          throw (VirtualMachineError) e;
        }
        logger.debug("Unexpected error while reaping abandoned connections.", e);
      }
    }
  }

  static final class Bookkeeping extends PhantomReference<Object> {
    private final Runnable onClose;
    private final AtomicBoolean recorded = new AtomicBoolean(false);

    Bookkeeping(Object referent, ReferenceQueue<? super Object> queue, Runnable onClose) {
      super(referent, queue);
      this.onClose = onClose;
    }

    void recordClose() {
      if (!recorded.compareAndSet(false, true)) {
        return;
      }
      onClose.run();
    }
  }
}
