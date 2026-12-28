// Copyright 2018 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.buildeventstream;

import static com.google.common.truth.Truth.assertThat;

import com.google.devtools.build.lib.buildeventstream.PathConverter.FileUriPathConverter;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link PathConverter}. */
@RunWith(JUnit4.class)
public class PathConverterTest {

  @Test
  public void testPathToUriString() {
    assertThat(FileUriPathConverter.pathToUriString("/foo/bar"))
        .isEqualTo("file:///foo/bar");
  }

  @Test
  public void testWIndowsPathWithWhitespace() {
    // See https://blogs.msdn.microsoft.com/ie/2006/12/06/file-uris-in-windows/
    assertThat(FileUriPathConverter.pathToUriString("C:/Temp/Foo Bar.txt"))
        .isEqualTo("file:///C:/Temp/Foo%20Bar.txt");
  }

  @Test
  public void pathConversionMatchesJavaUri() throws Exception {
    for (String path : new String[] {"", "/", "//host/share", "C:/A B", "/a-._~/9", "/é/%2F?#"}) {
      checkPath(path);
    }
    for (char c = 0; c < 128; c++) {
      checkPath("/root/" + c + "/file");
    }
  }

  private static void checkPath(String path) throws Exception {
    String absolute = path.startsWith("/") ? path : "/" + path;
    assertThat(FileUriPathConverter.pathToUriString(path))
        .isEqualTo(new java.net.URI("file", "", absolute, null, null).toString());
  }
}
