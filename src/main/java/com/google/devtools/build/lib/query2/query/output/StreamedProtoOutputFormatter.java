// Copyright 2019 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.query2.query.output;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Iterables;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.concurrent.ExecutorUtil;
import com.google.devtools.build.lib.concurrent.MoreFutures;
import com.google.devtools.build.lib.packages.LabelPrinter;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.query2.engine.OutputFormatterCallback;
import com.google.devtools.build.lib.query2.proto.proto2api.Build;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import javax.annotation.Nullable;

/**
 * An output formatter that outputs a protocol buffer representation of a query result and outputs
 * the proto bytes to the output print stream. By taking the bytes and calling {@code mergeFrom()}
 * on a {@code Build.QueryResult} object the full result can be reconstructed.
 */
public class StreamedProtoOutputFormatter extends ProtoOutputFormatter
    implements HashOutputFormatter {
  private static final int OUTPUT_PARALLELISM = Runtime.getRuntime().availableProcessors();

  // At the issue's reported average target size, this produces roughly 0.5 MB chunks: large enough
  // to amortize task overhead without retaining the roughly 5 MB chunks used by the previous PR.
  @VisibleForTesting static final int TARGETS_PER_CHUNK = 50;

  private static final int HASH_OUTPUT_PARALLELISM = Math.min(4, OUTPUT_PARALLELISM);

  private static final ThreadFactory THREAD_FACTORY =
      Thread.ofPlatform().daemon().name("streamed-proto-output-", 0).factory();

  @Override
  public String getName() {
    return "streamed_proto";
  }

  @Override
  public void writeHashedTargets(
      Iterable<Target> targets,
      LabelPrinter labelPrinter,
      Map<Label, ByteString> hashes,
      OutputStream out)
      throws IOException, InterruptedException {
    // Rule-class definitions must appear on the first target of each class in stream order.
    if (HASH_OUTPUT_PARALLELISM > 1 && !includesRuleClassInfo()) {
      OutputFormatterCallback.processAllTargets(
          new ParallelCallback(out, labelPrinter, hashes, HASH_OUTPUT_PARALLELISM), targets);
      return;
    }
    CodedOutputStream codedOut = CodedOutputStream.newInstance(out);
    for (Target target : targets) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      codedOut.writeMessageNoTag(
          toTargetWithHash(target, labelPrinter, hashes.get(target.getLabel())));
    }
    codedOut.flush();
  }

  private Build.Target toTargetWithHash(
      Target target, LabelPrinter labelPrinter, @Nullable ByteString digest)
      throws InterruptedException {
    Build.Target.Builder record =
        toTargetProtoBuilder(target, labelPrinter, /* extraDataForAttrHash= */ "");
    if (digest != null) {
      record.setTransitiveHash(digest);
    }
    return record.build();
  }

  @Override
  public OutputFormatterCallback<Target> createPostFactoStreamCallback(
      final OutputStream out, final QueryOptions options, LabelPrinter labelPrinter) {
    // rule_class_info is emitted for the first rule in the stream with a given key. Parallel target
    // construction would race that stateful first-seen decision even though writes remain ordered.
    if (options.getParallelStreamedProtoOutput() && !options.getProtoRuleClasses()) {
      return new ParallelCallback(out, labelPrinter, /* hashes= */ null, OUTPUT_PARALLELISM);
    }
    return new OutputFormatterCallback<Target>() {
      private final CodedOutputStream codedOut = CodedOutputStream.newInstance(out);

      @Override
      public void processOutput(Iterable<Target> partialResult)
          throws IOException, InterruptedException {
        for (Target target : partialResult) {
          if (Thread.interrupted()) {
            throw new InterruptedException();
          }
          codedOut.writeMessageNoTag(toTargetProtoBuffer(target, labelPrinter));
          codedOut.flush();
        }
      }
    };
  }

  /** Serializes bounded chunks in parallel and writes their bytes in input order. */
  private final class ParallelCallback extends OutputFormatterCallback<Target> {
    private final OutputStream out;
    private final LabelPrinter labelPrinter;
    @Nullable private final Map<Label, ByteString> hashes;
    private final ExecutorService executor;
    private final int maxPendingChunks;

    private ParallelCallback(
        OutputStream out,
        LabelPrinter labelPrinter,
        @Nullable Map<Label, ByteString> hashes,
        int parallelism) {
      this.out = out;
      this.labelPrinter = labelPrinter;
      this.hashes = hashes;
      this.executor = Executors.newFixedThreadPool(parallelism, THREAD_FACTORY);
      this.maxPendingChunks = 2 * parallelism;
    }

    @Override
    public void processOutput(Iterable<Target> partialResult)
        throws IOException, InterruptedException {
      // Only this thread writes. Draining futures from the front preserves input order even when
      // later chunks finish first. The bounded deque also stops consuming input when output lags.
      Deque<Future<Chunk>> pendingChunks = new ArrayDeque<>();
      try {
        for (List<Target> targets : Iterables.partition(partialResult, TARGETS_PER_CHUNK)) {
          Chunk chunk =
              pendingChunks.size() == maxPendingChunks
                  ? writeChunk(pendingChunks.removeFirst())
                  : new Chunk();
          pendingChunks.addLast(executor.submit(() -> serializeChunk(targets, chunk)));
        }
        while (!pendingChunks.isEmpty()) {
          writeChunk(pendingChunks.removeFirst());
        }
      } finally {
        pendingChunks.forEach(future -> future.cancel(/* mayInterruptIfRunning= */ true));
      }
    }

    // Owned by one worker until its Future completes, then by the ordered writer.
    // Do not keep a large backing array alive after an unusually large chunk.
    private static final class Chunk extends ByteArrayOutputStream {
      private static final int MAX_REUSABLE_CAPACITY = 64 * 1024;
      private final CodedOutputStream codedOut = CodedOutputStream.newInstance(this);

      // A stalled consumer can hold all completed chunks. Keep their large
      // arrays exact-sized without copying the ordinary reusable buffers.
      void trimOversized() {
        if (buf.length > MAX_REUSABLE_CAPACITY && count < buf.length) {
          buf = toByteArray();
        }
      }

      void recycle() {
        reset();
        if (buf.length > MAX_REUSABLE_CAPACITY) {
          buf = new byte[32];
        }
      }
    }

    private Chunk serializeChunk(List<Target> targets, Chunk chunk)
        throws IOException, InterruptedException {
      CodedOutputStream codedOut = chunk.codedOut;
      for (Target target : targets) {
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        codedOut.writeMessageNoTag(
            hashes == null
                ? toTargetProtoBuffer(target, labelPrinter)
                : toTargetWithHash(target, labelPrinter, hashes.get(target.getLabel())));
      }
      codedOut.flush();
      chunk.trimOversized();
      return chunk;
    }

    private Chunk writeChunk(Future<Chunk> future) throws IOException, InterruptedException {
      // Future.get() can return a completed chunk even when the writer has been interrupted.
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Chunk chunk =
          MoreFutures.waitForFutureAndGetWithCheckedException(
              future, /* cancelOnInterrupt= */ true, IOException.class);
      chunk.writeTo(out);
      chunk.recycle();
      return chunk;
    }

    @Override
    public void close(boolean failFast) {
      // processOutput drains all work on success. On failure, cancel remaining work without
      // replacing the primary query, output, or interruption failure during cleanup.
      if (!executor.isShutdown() && ExecutorUtil.uninterruptibleShutdownNow(executor)) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
