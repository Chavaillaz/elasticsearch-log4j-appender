# Elasticsearch Appender

[v1]: https://github.com/chavaillaz/elasticsearch-log4j-appender/blob/1.0.0/README.md
[v2]: https://github.com/chavaillaz/elasticsearch-log4j-appender/blob/2.1.3/README.md
[v3]: https://github.com/chavaillaz/elasticsearch-log4j-appender/blob/3.1.2/README.md

![Quality Gate](https://github.com/chavaillaz/elasticsearch-log4j-appender/actions/workflows/code-quality.yml/badge.svg)
![Dependency Check](https://github.com/chavaillaz/elasticsearch-log4j-appender/actions/workflows/dependency-check.yml/badge.svg)
[![Maven Central](https://maven-badges.sml.io/sonatype-central/com.chavaillaz/elasticsearch-log4j-appender/badge.svg?subject=Maven%20Central&color=blue)](https://maven-badges.sml.io/sonatype-central/com.chavaillaz/elasticsearch-log4j-appender)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

Elasticsearch appender allows you to send log events directly from Log4j to an Elasticsearch cluster. The delivery of
logs is asynchronous (i.e. not on the main thread) and therefore will not block execution of the program.

| Appender version | Log4j version | Elastic version | Java version | Documentation   |
|------------------|---------------|-----------------|--------------|-----------------|
| 1.0.0            | 1.2.17        | 7.x             | 11+          | [Version 1][v1] |
| 2.0.0            | 2.17.1        | 7.x             | 17+          | [Version 2][v2] |
| 2.1.0            | 2.17.2        | 8.x             | 17+          | [Version 2][v2] |
| 2.1.1            | 2.19.0        | 8.x             | 17+          | [Version 2][v2] |
| 2.1.2            | 2.20.0        | 8.x             | 17+          | [Version 2][v2] |
| 2.1.3            | 2.24.1        | 8.x             | 17+          | [Version 2][v2] |
| 3.0.0            | 2.24.1        | 8.x             | 17+          | [Version 3][v3] |
| 3.0.1            | 2.24.3        | 8.x             | 17+          | [Version 3][v3] |
| 3.0.2            | 2.25.1        | 8.x             | 17+          | [Version 3][v3] |
| 3.1.0            | 2.25.1        | 9.x             | 17+          | [Version 3][v3] |
| 3.1.1            | 2.25.3        | 9.x             | 17+          | [Version 3][v3] |
| 3.1.2            | 2.25.4        | 9.x             | 17+          | [Version 3][v3] |
| 4.0.0            | 2.26.1        | 9.x             | 21+          | See below       |

## Installation

The dependency is available in Maven Central (see badge and table above for the version):

```xml
<dependency>
    <groupId>com.chavaillaz</groupId>
    <artifactId>elasticsearch-log4j-appender</artifactId>
</dependency>
```

On the module path, the appender is the module `com.chavaillaz.appender.log4j.elastic`, which opens its
package to Log4j2 to be built as a plugin. The Elasticsearch client declaring no module name, the appender
requires it by the names Java derives from its jars, `elasticsearch.java` and `elasticsearch.rest5.client`,
which these jars keep as long as they keep the names Maven gives them.

You then have to configure Log4j to include this appender (see configuration section below).

### Snapshots

Every push to `master` passing the code quality checks publishes its snapshot, under the version of its POM, to
[GitHub Packages](https://github.com/chavaillaz/elasticsearch-log4j-appender/packages), for an application to try
a change before its release. Maven downloads the latest build of that version once it looks for a newer one: once
a day, or at every build run with `-U`. GitHub asks for a token to download from it, even for a public package: a
personal access token (classic) with the `read:packages` scope, which goes in the settings of Maven
(`~/.m2/settings.xml`) under the identifier of the repository the application declares:

```xml
<repository>
    <id>github-elasticsearch-log4j-appender</id>
    <url>https://maven.pkg.github.com/chavaillaz/elasticsearch-log4j-appender</url>
    <releases>
        <enabled>false</enabled>
    </releases>
</repository>
```

```xml
<server>
    <id>github-elasticsearch-log4j-appender</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>YOUR_TOKEN</password>
</server>
```

## Configuration

In the Log4j configuration file, add a new appender `ElasticsearchAppender` using package
`com.chavaillaz.appender.log4j.elastic` with the following properties:

| Appender property          | Default value               | Description                                                                                                                               |
|----------------------------|-----------------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| Application                | `unknown`                   | The name of the application generating the logs.                                                                                          |
| Host                       | `${hostName}`               | The name of the host on which the application is running, by default the name of the machine as Log4j2 gives it.                          |
| Environment                | `local`                     | The name of the environment in which the application is running.                                                                          |
| Converter                  | `[...].DefaultLogConverter` | The class converting logging events into key/value documents, built through its public constructor taking the configuration.              |
| Index                      | `ha`                        | The name of the Elasticsearch index, alias or data stream to which the documents are sent.                                                |
| IndexSuffix                | -                           | The suffix added to the index name, the date of each event in a format pattern suitable for `DateTimeFormatter`.                          |
| Url                        | -                           | The address of Elasticsearch in the format `scheme://host:port/path`, the path a proxy serves it under if any, without credentials.       |
| UrlTrusted                 | `false`                     | The flag to trust any certificate Elasticsearch presents over HTTPS, a self-signed one for instance, without verifying its host name.     |
| User                       | -                           | The username to use as credentials to access Elasticsearch.                                                                               |
| Password                   | -                           | The password to use as credentials to access Elasticsearch.                                                                               |
| ApiKey                     | -                           | The API key (already encoded) to use as credentials to access Elasticsearch.                                                              |
| FlushThreshold             | `100`                       | The threshold number of messages triggering the transmission of documents to the server.                                                  |
| FlushInterval              | `5000`                      | The time (ms) between two automatic flushes, which are triggering the transmission of logs, even if not reaching the defined threshold.   |
| FlushLevel                 | -                           | The minimum level (e.g. `WARN`) of an event flushing the documents right after it, rather than waiting for the threshold or the interval. |
| MaxConcurrentTransmissions | `4`                         | The maximum number of bulk requests sent at the same time.                                                                                |
| MaxPendingDocuments        | `10000`                     | The maximum number of documents waiting to be sent or retried, sent once reached, or the oldest discarded past it during a retry backoff. |
| MaxRequestDocuments        | `2147483647`                | The maximum number of documents in a bulk request, a bigger batch being split into several requests.                                      |
| MaxPendingBytes            | `9223372036854775807`       | The maximum estimated size (bytes) of the documents waiting to be sent or retried, bounding them as `MaxPendingDocuments` does.           |
| MaxRequestBytes            | `5242880`                   | The maximum estimated size (bytes) of a bulk request, a heavier batch being split into several requests.                                  |
| MaxConsecutiveFailures     | `5`                         | The maximum number of failed attempts in a row for the same documents before they are discarded.                                          |
| MaxQueuedEvents            | `10000`                     | The maximum number of events waiting to be converted, the oldest one being discarded past it.                                             |
| RetryBackoff               | `1000`                      | The base delay (ms) before retrying a failed transmission, doubling with each consecutive failure, `0` retrying at once.                  |
| MaxRetryBackoff            | `30000`                     | The maximum delay (ms) between two retries.                                                                                               |
| TransmissionTimeout        | `60000`                     | The maximum time (ms) a bulk request takes before it counts as failed and is retried, `0` only failing one unanswered for a minute.       |
| CloseTimeout               | `5000`                      | The maximum time (ms) a stop waits for the documents still pending, while the `shutdownTimeout` of the Log4j configuration is `0`.        |

Note that `Url` is the only mandatory configuration, except if you need to override the default value of other ones.

An attribute takes its value from the environment through the lookups of Log4j2: `Url="${env:ELASTIC_URL}"`
reads the variable `ELASTIC_URL`, and `Application="${env:APP:-unknown}"` falls back to `unknown` while `APP`
is unset. Versions before 4.0 read the defaults of several attributes from such variables themselves.

A document holds `datetime`, `host`, `environment`, `application`, `logger`, `level`, `logmessage` and `thread`, with
`class` and `stacktrace` for an exception, and each entry of the `ThreadContext` as a field of its own. The
[common library](https://github.com/chavaillaz/common-log4j-appender#5-conversion-optional) details them, the length
they are cut at, and how to write others by extending `DefaultLogConverter`.

The documents the appender gives up on reach an appender of Log4j2 nested in its element, as lines of JSON: a
`RollingFile` writing the message alone (`%m%n`) keeps them as newline-delimited JSON, rotated, compressed, with
the permissions and the retention it is given (see the
[common library](https://github.com/chavaillaz/common-log4j-appender#observability)). The appender starts and
stops it itself, so that the documents its stop reports still reach it.

`Application`, `Host`, `Environment`, `Converter` and the properties from `FlushThreshold` on are those every
appender built on the common library takes, the latter tuning the delivery of the documents, as the
[common library](https://github.com/chavaillaz/common-log4j-appender#configuration-reference) details them.
`MaxRequestBytes` keeps each bulk request under the `http.max_content_length` of Elasticsearch (100MB by
default), so that the documents piling up during an outage are sent back in several requests rather than
in a single one Elasticsearch refuses for its size: raise it along with that setting, or lower it for a
cluster accepting less, or for a proxy in front of it, such as nginx (1MB by default).

The attempts `MaxConsecutiveFailures` allows are used up in some 25 seconds by default when the cluster refuses the
connections. One away for longer, while it restarts for instance, costs the documents logged at the beginning of
that time, which go to the nested appender if any. Raise this setting to ride out a longer outage, up to `2147483647`
to keep the documents until `MaxPendingDocuments` or `MaxPendingBytes` is reached. A document the cluster never
accepts, for a mapping conflict for instance, is then retried for good, each attempt holding the other documents back
for up to `MaxRetryBackoff`.

The size of a request is an estimate, which leaves out the characters JSON escapes, such as the line feeds of a
stack trace. A request refused for its size all the same, or cut short by a node closing the connection on it, is
sent again in two halves, one after the other, and so on down to a single document, which is then refused like any
other: a warning of the status logger tells when a lower `MaxRequestBytes` would avoid this. The halves share the
`TransmissionTimeout` of a single request, and the documents no time is left for are sent again later.

A document that cannot be written as JSON, one of another `Converter` referring to itself for instance, is refused
on its own, like one Elasticsearch refuses: the others are sent without it.

A bulk request left without an answer for 80% of `TransmissionTimeout`, 48 seconds by default, or for a minute
when it is `0`, fails and has its connection closed. A node or a proxy that hangs while keeping its connections
open would otherwise end up with all those of the client, and nothing be sent any more once it answers again.
The next attempt opens a new connection, for which it has 10 seconds, and as much for its TLS handshake: keep
`TransmissionTimeout` long enough for that and for the answer.

The certificate of Elasticsearch is verified unless `UrlTrusted` is set, along with the host it names. Versions
before 4.0 trusted any certificate, and version 4.0 did not check that host, because of a flaw in its HTTP client
(CVE-2026-71290): a node whose certificate does not name the host of `Url` is now refused, and needs one that
does, or `UrlTrusted`.

The JVM does not know the authority Elasticsearch creates on its first start, `config/certs/http_ca.crt`, nor the
one of a company. Put its certificate in a file of its own, which the `Ssl` element of Log4j2 then names:

```shell
keytool -importcert -noprompt -alias elasticsearch -file http_ca.crt \
        -keystore elasticsearch.p12 -storetype PKCS12 -storepass changeit
```

```xml
<ElasticsearchAppender name="ElasticSearch" Url="https://localhost:9200">
    <Ssl>
        <TrustStore location="/etc/myApplication/elasticsearch.p12" password="changeit" type="PKCS12"/>
    </Ssl>
</ElasticsearchAppender>
```

The appender then trusts the certificates of that file alone, and the rest of the application those of the JVM as
before. A `KeyStore` in the same element holds the certificate the appender presents, where Elasticsearch asks for
one. The host is verified whatever the `verifyHostName` of the element says, unless `UrlTrusted` is set, which wins
over the element.

### Data streams

The appender creates its documents rather than indexing them, as a data stream requires: `Index` names an index, an
alias or a data stream. The API key, or the role of the user, needs the privilege `create_doc` on it, along with
`auto_configure` for Elasticsearch to create it, or to map a field it does not have yet. A document does not replace
another one either, as it did before version 4.1 when an ingest pipeline gave both the same `_id`.

A data stream also requires an `@timestamp`, while the documents of the default converter hold the date of their
event in `datetime`. Its index template copies it, for instance `PUT _index_template/my-logs` with:

```json
{
  "index_patterns": ["my-logs"],
  "data_stream": {},
  "template": {
    "mappings": {
      "properties": {
        "datetime": { "type": "date", "copy_to": "@timestamp" }
      }
    }
  }
}
```

The names `logs-*-*` have a template in Elasticsearch which does not suit these documents: it expects an object in
`host`, where they hold a name, and dates them by their arrival. A data stream with a failure store keeps there the
documents it refuses, Elasticsearch answering as if it had created them: the appender counts them as transmitted, as
sending them again would only add a copy there, and reports them on the status logger.

### Shutdown

Log4j2 stops the appender when the JVM ends, and the appender then sends the documents it still holds, for
`CloseTimeout` at most. With the Servlet API on the class path, Log4j2 takes the application for one its servlet
container stops, and installs no shutdown hook. Nothing stops the appender when the JVM ends, and the documents it
still holds are neither sent nor reported as dropped.

In a servlet container, add `org.apache.logging.log4j:log4j-jakarta-web`, in the version of your Log4j2, which stops
the appenders along with the web application: without it, their threads outlive that application as well. It gives
each of them 30 seconds, whatever `shutdownTimeout` and `CloseTimeout` say, unless the context parameter
`log4j.stop.timeout` sets another number of seconds. In any other program, one embedding its server included, put
`log4j2.shutdownHookEnabled = true` in a `log4j2.component.properties` file on the class path, or end with
`LogManager.shutdown()`. A Spring Boot application started by its `main` method needs neither, Spring Boot stopping
Log4j2 itself.

## XML file example

```xml
<?xml version="1.0" encoding="UTF-8"?>
<Configuration status="INFO">
    <Appenders>
        <Console name="Console" target="SYSTEM_OUT">
            <PatternLayout pattern="%d{HH:mm:ss.SSS} [%t] %-5level %logger{36} - %msg%n"/>
        </Console>
        <ElasticsearchAppender name="ElasticSearch">
            <Application>myApplication</Application>
            <Environment>${env:ENV:-local}</Environment>
            <Converter>com.chavaillaz.appender.log4j.DefaultLogConverter</Converter>
            <Index>ha</Index>
            <IndexSuffix>-yyyy.MM</IndexSuffix>
            <Url>https://localhost:9200</Url>
            <User>elastic</User>
            <Password>${env:ELASTIC_PASSWORD}</Password>
            <FlushThreshold>100</FlushThreshold>
            <FlushInterval>5000</FlushInterval>
            <FlushLevel>ERROR</FlushLevel>
            <RollingFile name="DeadLetters" fileName="/var/log/myApplication/dead-letters.ndjson"
                         filePattern="/var/log/myApplication/dead-letters-%d{yyyy-MM-dd}.ndjson.gz"
                         filePermissions="rw-------">
                <PatternLayout pattern="%m%n"/>
                <TimeBasedTriggeringPolicy/>
            </RollingFile>
        </ElasticsearchAppender>
    </Appenders>
    <Loggers>
        <Root level="INFO">
            <AppenderRef ref="Console"/>
            <AppenderRef ref="ElasticSearch"/>
        </Root>
    </Loggers>
</Configuration>
```

The appender reports its own failures, a transmission that failed or documents it had to discard, on the
status logger of Log4j2 rather than through a logger of its own, which would feed them back into the
appender. The `status` attribute of the `Configuration` element shows them from the level it names.

The logs of the client sending the documents would feed the appender the same way, each request logging what
the next one sends. The appender leaves out the events below `INFO` of its loggers (`org.apache.hc`,
`co.elastic.clients` and `jakarta.json`), those of an application using the same libraries included, along with
those of the JDK about its connections, and from `INFO` on the ones about its own requests alone. Another
appender of the same logger, such as the `Console` above, still gets them.

At `DEBUG`, these logs hold the headers of each request, and with them the password or the API key of the
appender, which versions before 4.1 sent to the index like any other event. Where one ran with the root logger
at `DEBUG` or `TRACE`, replace these credentials: anyone who can read the index can read them.

An Elasticsearch client traces its requests with OpenTelemetry by default, and takes the global instance for
that when it is created. The one of the appender does not: created with the first log, it would keep the
application from registering an instance of its own afterwards.

## Contributing

A feature request or a bug report is welcome as an issue, and a change as a pull request from a fork.

The build needs **JDK 21 or later** and Maven 3.9 or later, and says so on an older one. Its tests start
Elasticsearch in a container through [Testcontainers](https://java.testcontainers.org), which needs Docker
running. Everything the build checks runs with:

```shell
mvn verify
```

A change is ready once that passes, which takes:

- **Tests covering it.** They assert with [AssertJ](https://assertj.github.io/doc/), and each is named by a
  sentence saying what the appender does (its `@DisplayName`). A test still running after a minute fails,
  rather than leaving the build hung on it, the start of the cluster being given ten minutes.
- **Imports in order**, which Checkstyle verifies (see [checkstyle.xml](checkstyle.xml)): the static ones,
  then those of `java`, `javax` and `jakarta`, then those of third parties, then those of `com.chavaillaz`,
  each group sorted alphabetically and separated from the next by a blank line, with no star import and none
  left unused.
- **No compiler warning.** Every check of the compiler is on (`-Xlint:all`), and a warning fails the build,
  on JDK 21 as on any later one, whose compiler adds checks of its own.

Every pull request, and every push to `master`, is built that way on Java 21 and on the latest long-term
support version, with the coverage of the tests measured, and failing once they cover less than 80% of the lines
or of the branches of the appender: `mvn clean -Pcoverage verify` writes the same report to `target/site/jacoco`,
the `clean` keeping the data of an earlier build out of it.

### Releasing

A release is made by the maintainer, from a clean working tree of `master` as it is on GitHub, or of the branch
of an earlier version (such as `2.2.x`): `sh release.sh` asks for the version, offering the one the POM builds
and asking twice for any other, sets it in the POM, and pushes that commit as a tag of the same name. If
anything stops it before that push, the branch and the tags stay as they were. `master` moves to the next minor
version, such as `2.2.0-SNAPSHOT` after `2.1.0`, and the branch of an earlier version to the next patch, such as
`2.2.2-SNAPSHOT` after `2.2.1`, unless it builds a later one already, in a commit of its own to push before the
next release: Maven sorts the snapshot of a version before its release.
Publishing a GitHub release for that tag then starts the [workflow](.github/workflows/maven-publish.yml)
building, signing and publishing the artifacts to Maven Central, and publishing the JAR to GitHub Packages. The
same workflow publishes the snapshot of `master` to GitHub Packages once the code quality checks pass on a push,
and can be run by hand on a branch to publish the snapshot of that branch.
The table at the top of this page lists every version released, a new major version pointing the rows of the
one before to the README of its last release.

## License

This project is under Apache 2.0 License.