/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hop.ui.core.dialog;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hop.core.IRunnableWithProgress;
import org.apache.hop.ui.testing.SwtBotTestBase;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A work that calls monitor.done() before it fails still has its failure passed on by run(). */
@Tag("uitest")
class ProgressMonitorDialogDoneUiTest extends SwtBotTestBase {

  /** Long enough for the event loop to see the shell disposed before the work has failed. */
  private static final long FAILURE_DELAY_MS = 300;

  @Test
  void aFailureAfterDoneIsPassedOn() {
    InvocationTargetException failure = new InvocationTargetException(new Exception("Logon"));

    assertSame(
        failure,
        runWithin(
            afterDone(
                monitor -> {
                  throw failure;
                })));
  }

  @Test
  void aRuntimeExceptionAfterDoneIsPassedOn() {
    IllegalStateException failure = new IllegalStateException("Unexpected answer");

    Exception thrown =
        runWithin(
            afterDone(
                monitor -> {
                  throw failure;
                }));

    assertSame(failure, assertInstanceOf(InvocationTargetException.class, thrown).getCause());
  }

  @Test
  void aWorkThatCallsSyncExecAfterDoneEnds() {
    assertNull(
        runWithin(
            monitor -> {
              monitor.done();
              display.syncExec(() -> {});
            }));
  }

  /**
   * Calls monitor.done(), gives the event loop time to see the shell disposed, then runs the rest.
   */
  private static IRunnableWithProgress afterDone(IRunnableWithProgress rest) {
    return monitor -> {
      monitor.done();
      Thread.sleep(FAILURE_DELAY_MS);
      rest.run(monitor);
    };
  }

  /**
   * Runs the work in the dialog and returns what run() threw, or null. The harness ends the test
   * instead of hanging the build when run() doesn't return.
   */
  private Exception runWithin(IRunnableWithProgress work) {
    AtomicReference<Exception> thrown = new AtomicReference<>();
    CountDownLatch ended = new CountDownLatch(1);
    withDialog(
        parent -> {
          try {
            new ProgressMonitorDialog(parent).run(false, work);
          } catch (InvocationTargetException | InterruptedException e) {
            thrown.set(e);
          } finally {
            ended.countDown();
          }
        },
        // The harness closes the shells left open once the interactions return: they wait for
        // run() so as not to cancel the work.
        bot -> {
          try {
            ended.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    return thrown.get();
  }
}
