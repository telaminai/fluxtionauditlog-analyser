package telamin.fluxtion.audit.analyser.analyser.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import telamin.fluxtion.audit.analyser.analyser.config.AppConfig;
import telamin.fluxtion.audit.analyser.analyser.session.SessionDriver;
import telamin.fluxtion.audit.analyser.analyser.session.resume.ResumeEvents;
import telamin.fluxtion.audit.analyser.analyser.session.resume.SessionResumeStore;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static telamin.fluxtion.audit.analyser.analyser.ui.AsyncOpenInterleavingFrameTest.*;

/** Exercises the real context boundary without ever showing or focusing a window. */
class AssistantHistoryPrivacyFrameTest {
    @Test
    void recentBundleNamesAndNotesStayOnTheMachine(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                assertFalse(f.frame.isVisible());
                AppConfig cfg = (AppConfig) field(f.frame, "config");
                cfg.addRecentBundle(tmp.resolve("DEMO-other-work.fexp").toString(), "DEMO-other-identity", "DEMO-private-note");
                var result = f.ex.render("context", Map.of());
                assertTrue(result.ok(), result.toJson());
                String context = result.toJson();
                assertFalse(context.contains("DEMO-other-work"), "E26: unopened bundle paths must not reach an assistant");
                assertFalse(context.contains("DEMO-other-identity"));
                assertFalse(context.contains("DEMO-private-note"));
                var projection = f.ex.render("context", Map.of("sections", List.of("project")));
                assertTrue(projection.ok(), projection.toJson());
                String selected = projection.toJson();
                assertFalse(selected.contains("DEMO-other-work"), "a section projection cannot bypass the boundary");
                assertEquals(1, cfg.recentBundles.size(), "the person's history remains intact");
                assertFalse(f.frame.isVisible());
            });
        }
    }

    @Test
    void anUnacceptedRecoveryOfferDoesNotDiscloseItsFiles(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                SessionDriver session = (SessionDriver) field(f.frame, "session");
                session.submit(new ResumeEvents.Activated(null));
                var recovery = session.processor().sessionRecovery;
                var saved = new SessionResumeStore.Snapshot(SessionResumeStore.NO_PROJECT, "2026-12-29T12:00:00Z",
                        List.of(new SessionResumeStore.Identity("log", tmp.resolve("DEMO-previous-session.yaml").toString(), null, null)), Map.of());
                session.submit(new ResumeEvents.OfferLoaded(recovery.generation(), SessionResumeStore.NO_PROJECT, saved, null));
                assertNotNull(recovery.candidate(), "the person's recovery offer is retained");
                var result = f.ex.render("context", Map.of());
                assertTrue(result.ok(), result.toJson());
                String context = result.toJson();
                assertFalse(context.contains("DEMO-previous-session"), "E26: an unaccepted restore is other work");
                assertFalse(f.frame.isVisible());
            });
        }
    }
    @Test
    void pictureAndReelCannotPaintThePrivateStartHistory(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                AppConfig cfg = (AppConfig) field(f.frame, "config");
                cfg.recentProjects.add(tmp.resolve("DEMO-other-project").toString());
                StartPanel start = (StartPanel) field(f.frame, "startPanel");
                start.setRecentProjects(cfg.recentProjects);
                try {
                    var show = MainFrame.class.getDeclaredMethod("showWorkspace", boolean.class);
                    show.setAccessible(true);
                    show.invoke(f.frame, true);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                f.frame.getContentPane().setSize(500, 400);
                assertNull(f.frame.composeImage(f.frame.getContentPane()),
                        "E26: picture/reel composition must refuse the private start page");
                var control = (telamin.fluxtion.audit.analyser.analyser.llm.AppControl) field(f.frame, "actionControl");
                Path output = tmp.resolve("private-picture.png");
                var refused = control.screenshot(output.toString(), "window");
                assertFalse(refused.ok());
                assertTrue(refused.error().contains("private history"));
                assertFalse(java.nio.file.Files.exists(output));
                assertTrue(start.isVisible(), "the human start page is not hidden to take a picture");
                assertFalse(f.frame.isVisible());
            });
        }
    }

    @Test
    void pictureAndReelCannotPaintAnOpenRecentMenu(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                var menu = (javax.swing.JMenu) field(f.frame, "recentProjectsMenu");
                menu.add("DEMO-other-project");
                var manager = javax.swing.MenuSelectionManager.defaultManager();
                try {
                    manager.setSelectedPath(new javax.swing.MenuElement[]{menu, menu.getPopupMenu()});
                    f.frame.getContentPane().setSize(500, 400);
                    assertNull(f.frame.composeImage(f.frame.getContentPane()),
                            "E26: an open recent submenu is private even in an active workspace");
                    assertFalse(f.frame.isVisible());
                } finally { manager.clearSelectedPath(); }
            });
        }
    }

    @Test
    void privateRecoveryDetailsRemainReadableOnTheHumanStartPage(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                SessionDriver session = (SessionDriver) field(f.frame, "session");
                session.submit(new ResumeEvents.Activated(null));
                session.submit(new ResumeEvents.OfferLoaded(session.processor().sessionRecovery.generation(),
                        SessionResumeStore.NO_PROJECT, null, "Cannot read DEMO-private-recovery-file"));
                try {
                    var refresh = MainFrame.class.getDeclaredMethod("refreshProjectPanel");
                    refresh.setAccessible(true); refresh.invoke(f.frame);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                var start = (StartPanel) field(f.frame, "startPanel");
                assertTrue(componentText(start).contains("DEMO-private-recovery-file"),
                        "privacy must not erase the person's recovery explanation");
                try {
                    var show = MainFrame.class.getDeclaredMethod("showWorkspace", boolean.class);
                    show.setAccessible(true); show.invoke(f.frame, true);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                f.frame.getContentPane().setSize(500, 400);
                assertNull(f.frame.composeImage(f.frame.getContentPane()), "private recovery details cannot enter a reel");
                var reply = f.ex.render("context", Map.of());
                assertTrue(reply.ok());
                assertFalse(reply.toJson().contains("DEMO-private-recovery-file"));
                assertFalse(f.frame.isVisible());
            });
        }
    }

    @Test
    void setAsideEditsFromALeftProjectStayOffAssistantContext(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                SessionDriver session = (SessionDriver) field(f.frame, "session");
                session.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileSetAside(
                        "…/DEMO-previous-project-unsaved.settings"));
                var reply = f.ex.render("context", Map.of());
                assertTrue(reply.ok(), reply.toJson());
                assertFalse(reply.toJson().contains("DEMO-previous-project"),
                        "E26: set-aside files belong to the project that was left");
                assertTrue(session.processor().profileOnDisk.state().toString().contains("DEMO-previous-project"),
                        "the local human recovery location is retained");
            });
        }
    }

    @Test
    void aPreviousProjectsSetAsideStatusCannotEnterAPicture(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                SessionDriver session = (SessionDriver) field(f.frame, "session");
                session.submit(new telamin.fluxtion.audit.analyser.analyser.session.SessionEvents.ProjectProfileSetAside(
                        "…/DEMO-previous-project-unsaved.settings"));
                var status = (javax.swing.JLabel) field(f.frame, "status");
                status.setText("Unsaved project edits kept in …/DEMO-previous-project-unsaved.settings — they could not be saved to the profile");
                f.frame.getContentPane().setSize(500, 400);
                assertNull(f.frame.composeImage(f.frame.getContentPane()),
                        "E26: a retained recovery filename in the status line is private too");
                assertTrue(status.getText().contains("DEMO-previous-project"), "human status is untouched");
            });
        }
    }

    @Test
    void anOpenProjectDoesNotListDefinitionsFromOwnSettings(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        var own = new AppConfig();
        own.reports.add(new telamin.fluxtion.audit.analyser.analyser.report.ReportSpec(
                "DEMO-own-report", "DEMO-own-title", "", "DEMO-own-notes", null, null, List.of()));
        own.walks.add(new telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec(
                "DEMO-own-walk", "DEMO-own-walk-title", "person", "", "", null, List.of(),
                List.of(new telamin.fluxtion.audit.analyser.analyser.walk.WalkSpec.Step(
                        "DEMO-own-caption", null, List.of())), Map.of()));
        own.eventProcessorFqns.add("com.acme.DEMOOwnProcessor");
        Path home = java.nio.file.Files.createDirectories(tmp.resolve("home"));
        var store = new telamin.fluxtion.audit.analyser.analyser.config.ConfigStore(
                home.resolve(".fluxtion-analyser/config"));
        store.save(own);
        Path profile = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(tmp.resolve("project"));
        telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.save(profile, new AppConfig(),
                new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                AppConfig loaded = (AppConfig) field(f.frame, "config");
                assertEquals(1, loaded.reports.size(), "control: the own-settings report was loaded");
                assertEquals(1, loaded.walks.size(), "control: the own-settings walk was loaded");
                assertTrue(loaded.eventProcessorFqns.contains("com.acme.DEMOOwnProcessor"));
                var opened = f.ex.render("open", Map.of("project", profile.toString()));
                assertTrue(opened.ok(), opened.toJson());
                for (String verb : List.of("context", "report", "walk")) {
                    var reply = f.ex.render(verb, Map.of());
                    if (verb.equals("context")) assertTrue(reply.ok(), reply.toJson());
                    else assertFalse(reply.ok(), "incomplete calls refuse and may list available definitions");
                    assertFalse(reply.toJson().contains("DEMO-own-"), verb + " must not list own-settings definitions");
                    assertFalse(reply.toJson().contains("DEMOOwnProcessor"), verb + " must not list own-settings processors");
                }
                assertFalse(f.frame.isVisible());
            });
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void machineExchangeIsNotProjectBundleDiscovery(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        Path machine = java.nio.file.Files.createDirectories(tmp.resolve("DEMO-machine-exchange"));
        java.nio.file.Files.writeString(machine.resolve("DEMO-other-bundle.fexp"), "not opened");
        Path profile = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(tmp.resolve("project"));
        var seed = new AppConfig();
        seed.projectExchangeDir = "missing-exchange"; // refused project directory falls back to machine settings
        telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.save(profile, seed,
                new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                AppConfig cfg = (AppConfig) field(f.frame, "config");
                cfg.assistantExports = true;
                cfg.assistantExportDir = machine.toString();
                for (boolean openProject : List.of(false, true)) {
                    if (openProject) assertTrue(f.ex.render("open", Map.of("project", profile.toString())).ok());
                    assertFalse(telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.of(cfg).fromProject(),
                            "control: the effective directory really is machine tier");
                    var reply = f.ex.render("context", Map.of());
                    assertTrue(reply.ok(), reply.toJson());
                    var context = (Map<String, Object>) reply.toMap().get("context");
                    var bundles = (Map<String, Object>) context.get("bundles");
                    assertNotNull(bundles);
                    assertEquals(List.of(), bundles.get("inProject"));
                    assertFalse(bundles.containsKey("inProjectDir"), "machine exchange location is not project discovery");
                    assertFalse(bundles.toString().contains("DEMO-machine-exchange"));
                    assertFalse(reply.toJson().contains("DEMO-other-bundle"));
                }
                assertFalse(f.frame.isVisible());
            });
        }
    }

    @Test
    void projectDiscoveryDoesNotFollowLinksIntoAnotherProject(@TempDir Path tmp) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        Path root = java.nio.file.Files.createDirectories(tmp.resolve("project"));
        Path exchange = java.nio.file.Files.createDirectories(root.resolve("exchange"));
        java.nio.file.Files.writeString(exchange.resolve("DEMO-project-evidence.fexp"), "not opened");
        Path other = java.nio.file.Files.createDirectories(tmp.resolve("other-project"));
        Path secret = java.nio.file.Files.writeString(other.resolve("DEMO-other-project-evidence.fexp"), "not opened");
        java.nio.file.Files.createSymbolicLink(exchange.resolve("linked-folder"), other);
        java.nio.file.Files.createSymbolicLink(exchange.resolve("DEMO-external-file.fexp"), secret);
        Path profile = telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.pathFor(root);
        var seed = new AppConfig();
        seed.projectExchangeDir = "exchange";
        telamin.fluxtion.audit.analyser.analyser.config.ProjectProfile.save(profile, seed,
                new telamin.fluxtion.audit.analyser.analyser.config.SettingsShare());
        try (var f = new Frame(tmp)) {
            onEdt(() -> {
                AppConfig cfg = (AppConfig) field(f.frame, "config");
                cfg.assistantExports = true;
                assertTrue(f.ex.render("open", Map.of("project", profile.toString())).ok());
                assertTrue(telamin.fluxtion.audit.analyser.analyser.config.ExchangeDir.of(cfg).fromProject());
                var reply = f.ex.render("context", Map.of());
                assertTrue(reply.ok(), reply.toJson());
                assertTrue(reply.toJson().contains("DEMO-project-evidence.fexp"), "project discovery remains useful");
                assertFalse(reply.toJson().contains("DEMO-other-project-evidence"),
                        "E26: a linked child directory must not enumerate other project evidence");
                assertFalse(reply.toJson().contains("DEMO-external-file.fexp"),
                        "E26: an external file link is not this project's evidence");
                assertFalse(f.frame.isVisible());
            });
        }
    }

    private static String componentText(java.awt.Component c) {
        StringBuilder text = new StringBuilder();
        if (c instanceof javax.swing.JLabel label) text.append(label.getText());
        if (c instanceof javax.swing.text.JTextComponent field) text.append(field.getText());
        if (c instanceof java.awt.Container container)
            for (var child : container.getComponents()) text.append(componentText(child));
        return text.toString();
    }

}
