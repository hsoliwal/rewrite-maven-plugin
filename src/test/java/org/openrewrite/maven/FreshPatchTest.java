/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.maven;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Result;
import org.openrewrite.text.PlainText;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FreshPatchTest {
    @TempDir
    Path reports;

    private static class Probe extends AbstractRewriteDryRunMojo {
        final Path output;
        boolean changes;
        boolean ran;
        boolean concurrent;
        boolean ready = true;

        Probe(Path directory) throws ReflectiveOperationException {
            output = directory;
            project = new MavenProject();
            runPerSubmodule = true;
            configure("reportOutputDirectory", directory.toString());
        }

        void configure(String name, Object value) throws ReflectiveOperationException {
            Field field = AbstractRewriteDryRunMojo.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(this, value);
        }

        @Override
        protected void putState(State state) {
            // No Maven reactor in this focused fixture.
        }

        @Override
        protected boolean allProjectsMarked() {
            return ready;
        }

        @Override
        protected ExecutionContext executionContext(List<Throwable> errors) {
            return new InMemoryExecutionContext(errors::add);
        }

        @Override
        protected ResultsContainer listResults(ExecutionContext context) {
            ran = true;
            if (concurrent) {
                try {
                    Files.writeString(output.resolve("rewrite.patch"), "concurrent");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            if (!changes) {
                return new ResultsContainer(output, List.of());
            }
            PlainText file = PlainText.builder().sourcePath(Path.of("proof.txt")).text("fresh\n").build();
            return new ResultsContainer(output, List.of(new Result(null, file, List.of())));
        }
    }

    @Test
    void defaultNoChangeRetainsEarlierPatchAndFreshDirectoryAvoidsIt() throws Exception {
        Path previous = Files.writeString(reports.resolve("rewrite.patch"), "earlier");
        new Probe(reports).execute();
        assertEquals("earlier", Files.readString(previous));
        Path isolated = reports.resolve("isolated");
        new Probe(isolated).execute();
        assertFalse(Files.exists(isolated.resolve("rewrite.patch")));
    }

    @Test
    void defaultWritingStillOverwrites() throws Exception {
        Path previous = Files.writeString(reports.resolve("rewrite.patch"), "earlier");
        Probe probe = new Probe(reports);
        probe.changes = true;
        probe.execute();
        assertTrue(Files.readString(previous).contains("+fresh"));
    }

    private Probe strict() throws ReflectiveOperationException {
        Probe probe = new Probe(reports);
        probe.configure("requireFreshPatch", true);
        return probe;
    }

    @Test
    void rejectsEarlierPatchBeforeRunningRecipes() throws Exception {
        Path patch = Files.writeString(reports.resolve("rewrite.patch"), "earlier");
        for (boolean changes : List.of(false, true)) {
            Probe probe = strict();
            probe.changes = changes;
            MojoExecutionException error = assertThrows(MojoExecutionException.class, probe::execute);
            assertTrue(error.getMessage().contains("reportOutputDirectory"));
            assertFalse(probe.ran);
            assertEquals("earlier", Files.readString(patch));
        }
    }

    @Test
    void acceptsUnrelatedEntriesAndDoesNotCreateAnEmptyPatch() throws Exception {
        Path log = Files.writeString(reports.resolve("other.log"), "keep");
        strict().execute();
        assertFalse(Files.exists(reports.resolve("rewrite.patch")));
        assertEquals("keep", Files.readString(log));
    }

    @Test
    void createsFreshPatchAndRetainsFailOnResultsBehavior() throws Exception {
        Probe probe = strict();
        probe.changes = true;
        probe.configure("failOnDryRunResults", true);
        MojoExecutionException error = assertThrows(MojoExecutionException.class, probe::execute);
        assertTrue(error.getMessage().contains("would make changes"));
        assertTrue(Files.readString(reports.resolve("rewrite.patch")).contains("+fresh"));
    }

    @Test
    void doesNotOverwriteAnInterveningWriter() throws Exception {
        Probe probe = strict();
        probe.changes = true;
        probe.concurrent = true;
        MojoExecutionException error = assertThrows(MojoExecutionException.class, probe::execute);
        assertInstanceOf(java.nio.file.FileAlreadyExistsException.class, error.getCause());
        assertEquals("concurrent", Files.readString(reports.resolve("rewrite.patch")));
    }

    @Test
    void detectsAnInterveningPatchEvenWhenTheRecipeHasNoChanges() throws Exception {
        Probe probe = strict();
        probe.concurrent = true;
        assertThrows(MojoExecutionException.class, probe::execute);
        assertEquals("concurrent", Files.readString(reports.resolve("rewrite.patch")));
    }

    @Test
    void skippingOrDeferringDoesNotTouchTheReport() throws Exception {
        Path patch = Files.writeString(reports.resolve("rewrite.patch"), "earlier");
        Probe skipped = strict();
        skipped.rewriteSkip = true;
        skipped.execute();
        assertFalse(skipped.ran);
        Probe deferred = strict();
        deferred.runPerSubmodule = false;
        deferred.ready = false;
        deferred.execute();
        assertFalse(deferred.ran);
        assertEquals("earlier", Files.readString(patch));
    }

    @Test
    void checksTheDefaultModulePath() throws Exception {
        Probe probe = strict();
        probe.configure("reportOutputDirectory", null);
        probe.project.getBuild().setDirectory(reports.toString());
        Path patch = Files.createDirectory(reports.resolve("rewrite")).resolve("rewrite.patch");
        Files.writeString(patch, "module");
        assertThrows(MojoExecutionException.class, probe::execute);
        assertFalse(probe.ran);
        assertEquals("module", Files.readString(patch));
    }

    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void rejectsDanglingPatchLinkWithoutCreatingTheTarget() throws Exception {
        Path target = reports.resolve("missing");
        Path link = Files.createSymbolicLink(reports.resolve("rewrite.patch"), target);
        assertThrows(MojoExecutionException.class, strict()::execute);
        assertTrue(Files.isSymbolicLink(link));
        assertFalse(Files.exists(target));
    }
}
