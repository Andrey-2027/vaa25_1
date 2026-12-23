package org.ip.views.login;

import com.vaadin.flow.component.login.LoginForm;
import com.vaadin.flow.component.login.LoginI18n;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.WrappedSession;
import com.vaadin.flow.server.auth.AnonymousAllowed;
import jakarta.servlet.http.HttpSession;
import org.ip.security.MaintenanceLoginBlockedException;
import org.springframework.security.web.WebAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Route("/login")
@PageTitle("Login")
@AnonymousAllowed
public class LoginView extends com.vaadin.flow.component.html.Div implements BeforeEnterObserver {

    private final LoginForm loginForm;
    private LoginI18n currentI18n;

    public LoginView() {
        this.loginForm = new LoginForm();
        loginForm.setAction("login");
        applyI18n(createI18n());

        setSizeFull();
        setClassName("login-view");
        add(loginForm);
    }

    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        boolean hasError = event.getLocation().getQueryParameters().getParameters().containsKey("error");
        MaintenanceLoginBlockedException maintenanceError = consumeMaintenanceException();
        LoginI18n i18n = createI18n();
        if (!hasError) {
            applyI18n(i18n);
            loginForm.setError(false);
            return;
        }
        if (maintenanceError != null) {
            i18n.getErrorMessage().setTitle(maintenanceError.isPolicyUnavailable()
                    ? "Вход временно недоступен"
                    : "Вход закрыт на обслуживание");
            i18n.getErrorMessage().setMessage(maintenanceError.userMessage());
        }
        applyI18n(i18n);
        loginForm.setError(true);
    }

    public boolean isLoginErrorVisible() {
        return loginForm.isError();
    }

    public String currentErrorTitle() {
        return currentI18n.getErrorMessage().getTitle();
    }

    public String currentErrorMessage() {
        return currentI18n.getErrorMessage().getMessage();
    }

    private void applyI18n(LoginI18n i18n) {
        this.currentI18n = i18n;
        loginForm.setI18n(i18n);
    }

    private static MaintenanceLoginBlockedException consumeMaintenanceException() {
        VaadinRequest vaadinRequest = VaadinRequest.getCurrent();
        if (vaadinRequest != null) {
            WrappedSession session = vaadinRequest.getWrappedSession(false);
            if (session != null) {
                Object value = session.getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
                if (value instanceof MaintenanceLoginBlockedException blocked) {
                    session.removeAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
                    return blocked;
                }
            }
            return null;
        }
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpSession session = attrs.getRequest().getSession(false);
            if (session != null) {
                Object value = session.getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
                if (value instanceof MaintenanceLoginBlockedException blocked) {
                    session.removeAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
                    return blocked;
                }
            }
        }
        return null;
    }

    private LoginI18n createI18n() {
        LoginI18n i18n = new LoginI18n();
        i18n.setHeader(new LoginI18n.Header());
        i18n.getHeader().setTitle("Vaa25_1");
        i18n.getHeader().setDescription("ERP System");

        i18n.setForm(new LoginI18n.Form());
        i18n.getForm().setUsername("Username");
        i18n.getForm().setPassword("Password");
        i18n.getForm().setSubmit("Login");
        i18n.getForm().setForgotPassword("Forgot password?");

        i18n.setErrorMessage(new LoginI18n.ErrorMessage());
        i18n.getErrorMessage().setTitle("Login failed");
        i18n.getErrorMessage().setMessage("Check your username and password and try again.");

        return i18n;
    }
}
