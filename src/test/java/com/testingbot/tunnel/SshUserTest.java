package com.testingbot.tunnel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The SSH login of a tunnel: the name the API gives it, or the client key. */
class SshUserTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static App app() {
        App app = new App();
        app.setClientKey("the-key");
        return app;
    }

    @Test
    void isTheClientKeyWhenTheApiNamesNone() throws Exception {
        App app = app();
        assertThat(app.getSshUser()).isEqualTo("the-key");
        app.adoptApiSshUser(JSON.readTree("{\"ip\":\"203.0.113.4\",\"state\":\"READY\"}"));
        assertThat(app.getSshUser()).isEqualTo("the-key");
        app.adoptApiSshUser(JSON.readTree("{\"ssh_user\":null}"));
        assertThat(app.getSshUser()).isEqualTo("the-key");
        app.adoptApiSshUser(null);
        assertThat(app.getSshUser()).isEqualTo("the-key");
    }

    @Test
    void isTheNameTheApiGives() throws Exception {
        App app = app();
        app.adoptApiSshUser(JSON.readTree("{\"ssh_user\":\"the-key.4711\"}"));
        assertThat(app.getSshUser()).isEqualTo("the-key.4711");
    }

    @Test
    void doesNotOutliveItsTunnel() throws Exception {
        App app = app();
        app.adoptApiSshUser(JSON.readTree("{\"ssh_user\":\"the-key.4711\"}"));
        // rebuilt as a tunnel with an address of its own: the API names no login
        app.adoptApiSshUser(JSON.readTree("{\"ip\":\"203.0.113.4\"}"));
        assertThat(app.getSshUser()).isEqualTo("the-key");
    }

    @Test
    void ignoresANameThatIsNotOne() throws Exception {
        App app = app();
        for (String bad : new String[]{"", "a b", "-oProxyCommand=x", "k\\nx", "a/b", "x".repeat(65)}) {
            app.adoptApiSshUser(JSON.readTree(JSON.writeValueAsString(java.util.Map.of("ssh_user", bad))));
            assertThat(app.getSshUser()).as(bad).isEqualTo("the-key");
        }
    }
}
