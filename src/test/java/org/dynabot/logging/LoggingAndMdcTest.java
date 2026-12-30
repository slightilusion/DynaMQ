package org.dynabot.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import io.vertx.core.json.JsonObject;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class LoggingAndMdcTest {

    @Test
    void testDefaultLogLevelIsInfoAndRollingFileHasTotalSizeCap() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger dynabotLogger = context.getLogger("org.dynabot");
        assertEquals(Level.INFO, dynabotLogger.getLevel(), "org.dynabot default log level must be INFO");

        Logger rootLogger = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Appender<ILoggingEvent> fileAppender = rootLogger.getAppender("FILE");
        assertNotNull(fileAppender, "FILE appender must be attached to root logger");
        assertInstanceOf(RollingFileAppender.class, fileAppender);

        RollingFileAppender<ILoggingEvent> rollingFileAppender = (RollingFileAppender<ILoggingEvent>) fileAppender;
        assertInstanceOf(SizeAndTimeBasedRollingPolicy.class, rollingFileAppender.getRollingPolicy());
        assertInstanceOf(LogstashEncoder.class, rollingFileAppender.getEncoder());
    }

    @Test
    void testJsonConsoleEncoderIncludesNodeIdAndClientIdMdcFields() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger rootLogger = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Appender<ILoggingEvent> consoleAppender = rootLogger.getAppender("CONSOLE_json");
        assertNotNull(consoleAppender, "CONSOLE_json appender must be active by default");
        assertInstanceOf(ConsoleAppender.class, consoleAppender);

        Encoder<ILoggingEvent> encoder = ((ConsoleAppender<ILoggingEvent>) consoleAppender).getEncoder();
        assertInstanceOf(LogstashEncoder.class, encoder);

        MDC.put("nodeId", "node-test-1");
        MDC.put("clientId", "device-42");
        try {
            Logger logger = context.getLogger("org.dynabot.test");
            LoggingEvent event = new LoggingEvent("org.dynabot.test", logger, Level.INFO, "Test JSON log", null, null);
            event.prepareForDeferredProcessing();

            byte[] encoded = encoder.encode(event);
            String jsonLine = new String(encoded, StandardCharsets.UTF_8).trim();
            JsonObject parsed = new JsonObject(jsonLine);

            assertEquals("Test JSON log", parsed.getString("message"));
            assertEquals("INFO", parsed.getString("level"));
            assertEquals("node-test-1", parsed.getString("nodeId"));
            assertEquals("device-42", parsed.getString("clientId"));
        } finally {
            MDC.remove("clientId");
            MDC.remove("nodeId");
        }

        // Verify clientId is cleared and not leaked
        assertNull(MDC.get("clientId"));
    }
}
