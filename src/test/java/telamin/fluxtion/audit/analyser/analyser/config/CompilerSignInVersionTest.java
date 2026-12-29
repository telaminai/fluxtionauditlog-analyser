package telamin.fluxtion.audit.analyser.analyser.config;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;

class CompilerSignInVersionTest {
    @Test void theSignInInstructionNamesThePluginThisBuildUses() throws Exception {
        var matcher = Pattern.compile("<fluxtion.maven-plugin.version>([^<]+)</fluxtion.maven-plugin.version>")
                .matcher(Files.readString(Path.of("pom.xml")));
        assertTrue(matcher.find(), "the build's plugin version must be explicit");
        String version = matcher.group(1);
        assertEquals(version, CompilerSignIn.PLUGIN_VERSION, "the start page must not send a person to the old plugin");
        assertEquals("mvn com.telamin.fluxtion:fluxtion-maven-plugin:" + version + ":login", CompilerSignIn.LOGIN);
    }
}
