package com.axonivy.connector.docusign.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.axonivy.connector.docusign.auth.OAuth2Feature;
import com.axonivy.connector.docusign.auth.OAuth2Feature.Property;
import com.axonivy.connector.docusign.event.EnvelopeCompleted;

import ch.ivyteam.ivy.application.app.Application;
import ch.ivyteam.ivy.bpm.engine.client.BpmClient;
import ch.ivyteam.ivy.bpm.engine.client.ExecutionResult;
import ch.ivyteam.ivy.bpm.engine.client.element.BpmProcess;
import ch.ivyteam.ivy.bpm.exec.client.IvyProcessTest;
import ch.ivyteam.ivy.environment.AppFixture;
import ch.ivyteam.ivy.rest.client.mapper.JsonFeature;
import ch.ivyteam.ivy.rest.client.security.CsrfHeaderFeature;
import ch.ivyteam.ivy.scripting.objects.File;
import ch.ivyteam.ivy.security.ISession;
import ch.ivyteam.ivy.workflow.ICase;
import ch.ivyteam.ivy.workflow.ITask;
import ch.ivyteam.ivy.workflow.IWorkflowContext;
import ch.ivyteam.ivy.workflow.TaskState;

@IvyProcessTest(enableWebServer = true)
public class TestDocuSignDemo {
  private static final String SYSTEM_USER = "System user";
  @BeforeEach
  void beforeEach(AppFixture fixture) throws Exception {
    Path testKeyFile = Path.of(TestDocuSignDemo.class.getResource("testKey.pem").toURI());
    String prefix = "RestClients." + EnvelopeCompleted.REST_CLIENT_NAME;
    fixture.config(prefix + ".Url", DocuSignServiceMock.URI);
    fixture.config(prefix + ".Features", List.of(
        JsonFeature.class.getName(),
        OAuth2Feature.class.getName(),
        CsrfHeaderFeature.class.getName()));
    fixture.config(prefix + ".Properties." + Property.INTEGRATION_KEY, "test-key");
    fixture.config(prefix + ".Properties." + Property.SECRET_KEY, "not-my-secret");
    fixture.config(prefix + ".Properties." + Property.JWT_USE, Boolean.FALSE.toString());
    fixture.config(prefix + ".Properties." + Property.JWT_USER_ID, "test-user");
    fixture.config(prefix + ".Properties." + Property.JWT_KEY_FILE, testKeyFile.toAbsolutePath().toString());
    fixture.config(prefix + ".Properties." + Property.AUTH_BASE_URI, DocuSignServiceMock.URI + "/oauth");
    fixture.config(prefix + ".Properties.PATH.accountId", "placeholder");
    fixture.config(prefix + ".Properties.JSON.Serialization.PROPERTY_INCLUSION", "NON_NULL");
  }

  @Test
  public void main(BpmClient bpmClient, ISession session, Application app) throws Exception {
    ExecutionResult result = userFlow(bpmClient, session, app);
    com.axonivy.connector.docusign.connector.demo.Data docuSign = result.data().last();
    assertThat(docuSign.getEnvelopes()).hasSize(1);

    ITask signTask = result.workflow().activeTasks().get(0);
    assertThat(signTask.getState())
      .isEqualTo(TaskState.SUSPENDED);

    ITask system2Signing = result.workflow().activeTasks().stream()
      .filter(task -> Objects.equals(task.responsibles().displayName(), SYSTEM_USER))
      .findFirst().orElseThrow();
    assertThat(system2Signing.getState()).isEqualTo(TaskState.SUSPENDED);
    bpmClient.start()
      .task(system2Signing)
      .as().systemUser()
      .execute();

    ITask wait4Signing = result.workflow().activeTasks().get(1);
    assertThat(wait4Signing.getState())
      .isEqualTo(TaskState.WAITING_FOR_INTERMEDIATE_EVENT);
    fireIntermediateEvent(app, wait4Signing, docuSign.getEnvelopeId());

    assertThat(wait4Signing.getState()).isEqualTo(TaskState.SUSPENDED);
    ExecutionResult endResult = bpmClient.start()
      .task(wait4Signing)
      .as().systemUser()
      .execute();

    assertThat(endResult.bpmError())
      .isNull();
    assertThat(result.http().redirectLocation())
      .contains("?endedTaskId=");
    assertThat(wait4Signing.getState())
      .isEqualTo(TaskState.DONE);

    ITask completedTask = result.workflow().activeTasks().get(1);
    assertThat(completedTask.getState())
      .isEqualTo(TaskState.SUSPENDED);

    ICase activeCase = endResult.workflow().activeCase();
    assertThat(activeCase.documents().getAll()).isNotEmpty();
  }


  private ExecutionResult userFlow(BpmClient bpmClient, ISession session, Application app) throws IOException {
    File doc = new File("sampledDoc.pdf", false);
    doc.createNewFile();
    bpmClient.mock()
      .uiOf(BpmProcess.name("DemoESign").elementName("Upload Document"))
      .with((params, results) -> results.set("file", doc));
    ExecutionResult result = bpmClient.start()
      .process("DemoESign/startWf.ivp")
      .as().session(session)
      .execute();

    assertThat(result.http().redirectLocation()).containsSubsequence("http://localhost:",
      app.contextPath() + "/api/docuSignMock/oauth/auth?",
      "response_type=code&scope=signature+impersonation&client_id=test-key&redirect_uri=http%3A%2F%2Flocalhost%3A",
      "%2Foauth2%2Fcallback");
    ExecutionResult result2 = bpmClient.start()
      .task(result.workflow().executedTask())
      .withParam("code", "a-test-code")
      .as().session(session)
      .execute();
    return result2;
  }

  private void fireIntermediateEvent(Application app, ITask waitTask, String envelopeId) {
    var element = waitTask.getIntermediateEvent().getIntermediateEventElement();
    var workflowContext = IWorkflowContext.of(app.securityContext());
    workflowContext.fireIntermediateEvent(element, envelopeId, envelopeId, "test-event");
  }

}
