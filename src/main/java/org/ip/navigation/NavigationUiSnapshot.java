package org.ip.navigation;

import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.sidenav.SideNav;
import com.vaadin.flow.component.sidenav.SideNavItem;
import org.ipro.vaadin.telemetry.VaadinPresence;
import com.vaadin.flow.spring.annotation.SpringComponent;
import com.vaadin.flow.spring.annotation.UIScope;
import org.ipro.navigation.NavigationCatalog;
import org.ipro.navigation.NavigationFunctionsProvider;
import org.ipro.navigation.NavigationMenuReader;
import org.ipro.navigation.NavigationResolver;
import org.ipro.navigation.NavigationTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** One immutable projection (or load failure) per UI, shared by the shell and its section pages. */
@SpringComponent
@UIScope
public class NavigationUiSnapshot {
    public static final String LOAD_ERROR = "Не удалось загрузить меню. Обновите страницу или обратитесь к администратору.";
    private static final Logger log = LoggerFactory.getLogger(NavigationUiSnapshot.class);
    private final Supplier<NavigationTree> loader;
    private boolean loaded;
    private NavigationTree tree;

    @Autowired
    public NavigationUiSnapshot(NavigationMenuReader menus, NavigationFunctionsProvider functions,
                                NavigationResolver resolver,
                                ApplicationNavigationCommands commands) {
        this.loader = () -> {
            var catalog = NavigationCatalog.build(menus.currentMenu(), functions.indexed());
            return resolver.resolve(catalog,
                item -> commands.decide(item.function()).actionable());
        };
    }

    NavigationUiSnapshot(Supplier<NavigationTree> loader) {
        this.loader = loader;
    }

    /**
     * Adds the top-level sections to the menu, without nested items: the section page lists what is
     * inside. A load failure is a disabled line in place of the sections.
     */
    public void appendMenu(SideNav menu, Consumer<NavigationTree.Node> open) {
        if (!loaded) {
            try {
                tree = loader.get();
            } catch (RuntimeException failure) {
                log.error("Cannot load navigation for the current UI", failure);
            }
            loaded = true;
        }
        if (tree == null) {
            var error = new SideNavItem(LOAD_ERROR);
            error.setEnabled(false);
            menu.addItem(error);
        } else {
            tree.roots().forEach(node -> menu.addItem(menuItem(node, open)));
        }
    }

    private SideNavItem menuItem(NavigationTree.Node node, Consumer<NavigationTree.Node> open) {
        var item = new SideNavItem(node.title());
        if (!node.icon().isEmpty()) {
            try { item.setPrefixComponent(VaadinIcon.valueOf(node.icon()).create()); }
            catch (IllegalArgumentException ignored) { /* An unknown icon name shows no icon. */ }
        }
        item.getElement().addEventListener("click", event -> {
            if (event.getEventData().path("event.isTrusted").asBoolean(false)) {
                VaadinPresence.observedAction(item);
            }
            open.accept(node);
        }).addEventData("event.isTrusted");
        return item;
    }
}
