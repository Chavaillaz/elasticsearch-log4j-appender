package com.chavaillaz.appender.log4j.elastic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.hc.core5.http.io.HttpRequestHandler;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("Module path")
class ModulePathTest {

    @Test
    @DisplayName("Sends the event of an application running on the module path")
    void testApplicationOnTheModulePath(@TempDir Path directory) throws Exception {
        // Given: a JVM of its own, as the one of the tests resolves every module of the JDK, required or not
        AtomicInteger requests = new AtomicInteger();
        HttpRequestHandler handler = (request, response, context) -> {
            requests.incrementAndGet();
            response.setEntity(FakeNode.SUCCESS);
        };
        Path output = directory.resolve("output.txt");
        try (FakeNode node = new FakeNode(handler)) {
            Path configuration = Files.writeString(directory.resolve("log4j2.xml"), """
                    <Configuration status="WARN">
                        <Appenders>
                            <ElasticsearchAppender name="ElasticSearch" Url="%s" CloseTimeout="30000"/>
                        </Appenders>
                        <Loggers>
                            <Root level="INFO">
                                <AppenderRef ref="ElasticSearch"/>
                            </Root>
                        </Loggers>
                    </Configuration>
                    """.formatted(node.url()));
            String modulePath = System.getProperty("jdk.module.path") + File.pathSeparator + System.getProperty("java.class.path");
            Path tests = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            String module = ElasticsearchAppender.class.getPackageName();

            // When
            Process application = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--module-path", modulePath,
                    "--patch-module", module + "=" + tests,
                    "-Dlog4j2.configurationFile=" + configuration,
                    "--module", module + "/" + Application.class.getName())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                application.waitFor();
            } finally {
                application.destroyForcibly();
            }
        }

        // Then
        assertThat(requests).as(Files.readString(output)).hasValue(1);
    }

    /**
     * Logs an event, sent once the JVM exits.
     */
    static final class Application {

        public static void main(String[] args) {
            LogManager.getLogger(Application.class).info("message");
        }

    }

}
