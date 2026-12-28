// Copyright 2026 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.bazel.repository.decompressor;

import static com.google.common.truth.Truth.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Ensures that the binary packages the patched class ahead of the Maven copy. */
@RunWith(JUnit4.class)
public final class TarSkipReuseTest {
  @Test
  public void skipBufferIsReusedWithinOneReaderOnly() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes, 10240)) {
      TarArchiveEntry member = new TarArchiveEntry("ignored");
      member.setSize(9000);
      out.putArchiveEntry(member);
      out.write(new byte[9000]);
      out.closeArchiveEntry();
    }
    IdentityHashMap<byte[], Boolean> buffers = new IdentityHashMap<>();
    for (int pass = 1; pass <= 2; pass++) {
      List<Integer> requests = new ArrayList<>();
      ByteArrayInputStream archive =
          new ByteArrayInputStream(bytes.toByteArray()) {
            @Override
            public int read(byte[] dest, int off, int len) {
              if (dest.length != 512) { // Exclude TAR header reads.
                requests.add(len);
                buffers.put(dest, true);
              }
              return super.read(dest, off, len);
            }
          };
      try (TarArchiveInputStream reader = new TarArchiveInputStream(archive)) {
        assertThat(reader.getNextEntry().getName()).isEqualTo("ignored");
        assertThat(reader.skip(3)).isEqualTo(3);
        assertThat(reader.getNextEntry()).isNull();
      }
      // Explicit skip, two payload reads, record padding, and two block-tail reads.
      assertThat(requests).containsExactly(3, 8192, 805, 216, 8192, 1536).inOrder();
      assertThat(buffers).hasSize(pass);
    }
  }
}
