/*
 * Copyright 2026-Present Datadog, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.datadoghq.reggie.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphemeDataGeneratorTest {
  @Test
  void replaceGeneratedDataPreservesLf() {
    String source =
        "class GraphemeData {\n"
            + "  // BEGIN GENERATED DATA\n"
            + "  int old = 1;\n"
            + "  // END GENERATED DATA\n"
            + "}\n";
    String updated = GraphemeDataGenerator.replaceGeneratedData(source, "  int a = 2;\n");
    assertEquals(
        "class GraphemeData {\n"
            + "  // BEGIN GENERATED DATA\n"
            + "  int a = 2;\n"
            + "  // END GENERATED DATA\n"
            + "}\n",
        updated);
  }

  @Test
  void replaceGeneratedDataPreservesCrlf() {
    String source =
        "class GraphemeData {\r\n"
            + "  // BEGIN GENERATED DATA\r\n"
            + "  int old = 1;\r\n"
            + "  // END GENERATED DATA\r\n"
            + "}\r\n";
    String updated =
        GraphemeDataGenerator.replaceGeneratedData(source, "  int a = 2;\n  int b = 3;\n");
    assertEquals(
        "class GraphemeData {\r\n"
            + "  // BEGIN GENERATED DATA\r\n"
            + "  int a = 2;\r\n"
            + "  int b = 3;\r\n"
            + "  // END GENERATED DATA\r\n"
            + "}\r\n",
        updated);
  }

  @Test
  void replaceGeneratedDataUsesBeginMarkerLineEndingOnMixedFile() {
    String source =
        "class GraphemeData {\r\n"
            + "  // BEGIN GENERATED DATA\n"
            + "  int old = 1;\n"
            + "  // END GENERATED DATA\r\n"
            + "}\r\n";
    String updated =
        GraphemeDataGenerator.replaceGeneratedData(source, "  int a = 2;\n  int b = 3;\n");
    assertEquals(
        "class GraphemeData {\r\n"
            + "  // BEGIN GENERATED DATA\n"
            + "  int a = 2;\n"
            + "  int b = 3;\n"
            + "  // END GENERATED DATA\r\n"
            + "}\r\n",
        updated);
  }

  @Test
  void replaceGeneratedDataRejectsMissingMarkers() {
    assertThrows(
        IllegalStateException.class,
        () -> GraphemeDataGenerator.replaceGeneratedData("class GraphemeData {}\n", "x\n"));
  }

  @Test
  void checkRejectsMismatchedJdkFeature(@TempDir Path work) {
    int wrongFeature = Runtime.version().feature() + 1;
    var error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                GraphemeDataGenerator.main(
                    new String[] {"--check", work.toString(), Integer.toString(wrongFeature)}));
    assertTrue(error.getMessage().contains("Expected GA JDK " + wrongFeature), error.getMessage());
  }
}
