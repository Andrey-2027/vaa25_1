package org.ip.views.admin;

import java.util.function.Consumer;
import com.vaadin.flow.component.grid.Grid;

/** Vaadin 25 grid adapter; only viewport coordinates are exchanged, never loaded item references. */
final class DiagnosticsViewport {
    private DiagnosticsViewport() { }
    static void track(Grid<?> grid,Consumer<DiagnosticsState.Viewport> changed) {
        grid.getElement().addEventListener("diagnostics-viewport",e->{
            var json=e.getEventData();changed.accept(new DiagnosticsState.Viewport(
                    Math.max(0,json.path("event.detail.first").asInt(0)),Math.max(0,json.path("event.detail.top").asDouble(0)),Math.max(0,json.path("event.detail.left").asDouble(0))));
        }).addEventData("event.detail.first").addEventData("event.detail.top").addEventData("event.detail.left");
        grid.addAttachListener(e->grid.getElement().executeJs("""
                if(this.__diagnosticsViewportTracked)return;
                const table=this.shadowRoot?.querySelector('#table');if(!table)return;
                this.__diagnosticsViewportTracked=true;
                const report=()=>this.dispatchEvent(new CustomEvent('diagnostics-viewport',{
                  detail:{first:this._firstVisibleIndex??0,top:table.scrollTop,left:table.scrollLeft}}));
                let pending;table.addEventListener('scroll',()=>{clearTimeout(pending);pending=setTimeout(report,120);});
                this.addEventListener('focusout',report);this.addEventListener('click',report);
                """));
    }
    static void restore(Grid<?> grid,DiagnosticsState.Viewport viewport) {
        grid.getElement().executeJs("""
                const grid=this;
                const restore=()=>requestAnimationFrame(()=>{
                  const table=grid.shadowRoot?.querySelector('#table');if(!table)return;
                  grid.scrollToIndex($0);table.scrollTop=$1;table.scrollLeft=$2;
                });
                if(grid.loading){const done=()=>{if(!grid.loading){grid.removeEventListener('loading-changed',done);restore();}};
                  grid.addEventListener('loading-changed',done);
                }else restore();
                """,viewport.firstVisibleItem(),viewport.top(),viewport.left());
    }
}
