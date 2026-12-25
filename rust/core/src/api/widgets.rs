//! Room widgets: listing a Matrix room's widgets and running one for the app's
//! web view, which passes messages between the widget's page and [`WidgetSession`].

use std::sync::Arc;

use futures_util::StreamExt;

use super::{
    EstuaryCore,
    matrix_account::matrix_of,
    task::TaskHandle,
    types::{ChatRef, IntegrationPolicy, RoomWidget, WidgetClient},
};
use crate::{
    error::CoreError,
    networks::matrix::widgets::{WidgetEvents, WidgetRun},
    runtime,
};

/// Told a room's widgets, now and on every change.
#[uniffi::export(foreign)]
pub trait WidgetsListener: Send + Sync {
    fn on_widgets(&self, widgets: Vec<RoomWidget>);
}

/// What a running widget needs from the app (on core threads: return quickly).
#[uniffi::export(foreign)]
pub trait WidgetListener: Send + Sync {
    /// A message (JSON) to post into the widget's frame.
    fn on_message(&self, message: String);
    /// The widget asks for these capabilities: answer with [`WidgetSession::grant`].
    fn on_capabilities(&self, requested: Vec<String>);
    /// The widget, running, asks for more (MSC2974): if the user agrees, start it again and grant
    /// them along with the rest when it asks.
    fn on_more_capabilities(&self, requested: Vec<String>);
    /// The widget asks to confirm who the user is (an OpenID token): answer with
    /// [`WidgetSession::answer_identity`].
    fn on_identity(&self);
    /// The widget asks to show a page of its own in a dialog over the app (a modal widget):
    /// `definition` is JSON with its `url`, `name` (the dialog's title), `buttons` (`id`,
    /// `label`, `kind`, `disabled`) and `data`. Start it with
    /// [`EstuaryCore::matrix_open_modal_widget`]; when the dialog closes, tell this widget with
    /// [`WidgetSession::modal_closed`].
    fn on_open_modal(&self, definition: String);
    /// The dialog's widget (this one) turns its dialog's button `button` on or off.
    fn on_modal_button(&self, button: String, enabled: bool);
    /// The dialog's widget (this one) is done: close the dialog and pass `data` (JSON) to the
    /// widget that opened it.
    fn on_close_modal(&self, data: String);
}

struct Events(Arc<dyn WidgetListener>);

impl WidgetEvents for Events {
    fn message(&self, message: String) {
        self.0.on_message(message);
    }

    fn capabilities(&self, requested: Vec<String>) {
        self.0.on_capabilities(requested);
    }

    fn more_capabilities(&self, requested: Vec<String>) {
        self.0.on_more_capabilities(requested);
    }

    fn identity(&self) {
        self.0.on_identity();
    }

    fn open_modal(&self, definition: String) {
        self.0.on_open_modal(definition);
    }

    fn modal_button(&self, button: String, enabled: bool) {
        self.0.on_modal_button(button, enabled);
    }

    fn close_modal(&self, data: String) {
        self.0.on_close_modal(data);
    }
}

/// A widget being shown: load [`Self::url`] in its frame and pass its messages to
/// [`Self::post`]. Close it when the page goes.
#[derive(uniffi::Object)]
pub struct WidgetSession {
    run: WidgetRun,
}

#[uniffi::export]
impl WidgetSession {
    /// The widget's page, placeholders filled in.
    pub fn url(&self) -> String {
        self.run.url.clone()
    }

    /// Whether the widget's site lets it be shown in the app's frame: many sites refuse to be shown
    /// inside other pages, and the app then offers the browser. True if that can't be told.
    pub async fn framing_allowed(&self) -> bool {
        let check = self.run.framing_allowed();
        runtime::run(async move { Ok(check.await) }).await.unwrap_or(true)
    }

    /// Passes on a message the widget posted (JSON).
    pub fn post(&self, message: String) {
        self.run.from_widget(message);
    }

    /// The capabilities the user grants: of those last asked for, and any asked for earlier while
    /// running that they allowed.
    pub fn grant(&self, capabilities: Vec<String>) {
        self.run.grant(capabilities);
    }

    /// Grants more capabilities it asked for while running: `true` if it must start again to have
    /// them (some are the driver's to enforce), else they're given at once.
    pub fn grant_more(&self, capabilities: Vec<String>) -> bool {
        self.run.grant_more(capabilities)
    }

    /// Whether the widget may confirm who the user is (OpenID), for as long as it runs.
    pub fn answer_identity(&self, allowed: bool) {
        self.run.answer_identity(allowed);
    }

    /// The dialog this widget opened has closed: with the data (JSON) its widget gave, or
    /// `{"m.exited": true}` when the user closed it.
    pub fn modal_closed(&self, data: String) {
        self.run.modal_closed(data);
    }

    /// The user pressed button `id` of the dialog this widget is shown in.
    pub fn button_clicked(&self, id: String) {
        self.run.button_clicked(id);
    }

    /// The app's looks changed while the widget is open: `theme` and `colors` as in
    /// [`WidgetClient`].
    pub fn theme_changed(&self, theme: String, colors: String) {
        self.run.theme_changed(theme, colors);
    }
}

#[uniffi::export]
impl EstuaryCore {
    /// Follows the widgets of the Matrix room `chat`: the listener hears them now and after every
    /// change, until the handle is cancelled.
    pub fn matrix_watch_widgets(
        &self,
        chat: ChatRef,
        listener: Arc<dyn WidgetsListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let network = self.shared.accounts.get(&chat.account_id)?;
        let mut updates = matrix_of(&*network)?.widget_updates(&chat.id)?;
        Ok(TaskHandle::new(runtime::handle().spawn(async move {
            let mut last = None;
            while let Some(widgets) = updates.next().await {
                if last.as_ref() != Some(&widgets) {
                    last = Some(widgets.clone());
                    listener.on_widgets(widgets);
                }
            }
        })))
    }

    /// Whether the user may add and remove the Matrix room `chat`'s widgets.
    pub async fn matrix_can_manage_widgets(&self, chat: ChatRef) -> Result<bool, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            matrix_of(&*network)?.can_manage_widgets(&chat.id).await
        })
        .await
    }

    /// Adds the web page `url` to the Matrix room `chat` as a widget named `name` (its site's name
    /// if empty); returns the widget's id.
    pub async fn matrix_add_widget(&self, chat: ChatRef, url: String, name: String) -> Result<String, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            matrix_of(&*network)?.add_widget(&chat.id, &url, &name).await
        })
        .await
    }

    /// Removes the widget `widget_id` from the Matrix room `chat`.
    pub async fn matrix_remove_widget(&self, chat: ChatRef, widget_id: String) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            matrix_of(&*network)?.remove_widget(&chat.id, &widget_id).await
        })
        .await
    }

    /// The policies of Element's integration manager `manager` (a widget's
    /// [`RoomWidget::integration_manager`]) the user accepts by signing in there: to show first.
    pub async fn matrix_integration_policies(&self, chat: ChatRef, manager: String) -> Result<Vec<IntegrationPolicy>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            let policies = matrix_of(&*network)?.integration_policies(&manager).await?;
            Ok(policies.into_iter().map(|(name, url)| IntegrationPolicy { name, url }).collect())
        })
        .await
    }

    /// Whether `chat`'s account is signed in at integration manager `manager` this session (its
    /// widgets then open with the user's token there).
    pub fn matrix_integration_signed_in(&self, chat: ChatRef, manager: String) -> Result<bool, CoreError> {
        let network = self.shared.accounts.get(&chat.account_id)?;
        Ok(matrix_of(&*network)?.integration_signed_in(&manager))
    }

    /// Signs `chat`'s account in at integration manager `manager`, which learns the user's Matrix
    /// ID, accepting its policies at `accepted` (addresses) if it asks. Only once the user agreed.
    pub async fn matrix_integration_sign_in(&self, chat: ChatRef, manager: String, accepted: Vec<String>) -> Result<(), CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            matrix_of(&*network)?.integration_sign_in(&manager, &accepted).await
        })
        .await
    }

    /// Starts the widget `widget_id` of the Matrix room `chat`.
    pub async fn matrix_open_widget(
        &self,
        chat: ChatRef,
        widget_id: String,
        client: WidgetClient,
        listener: Arc<dyn WidgetListener>,
    ) -> Result<Arc<WidgetSession>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            let run = matrix_of(&*network)?
                .open_widget(&chat.id, &widget_id, client, Arc::new(Events(listener)))
                .await?;
            Ok(Arc::new(WidgetSession { run }))
        })
        .await
    }

    /// Starts the page that widget `opener_id` of the Matrix room `chat` asked to show in a dialog
    /// ([`WidgetListener::on_open_modal`]'s `definition`). It runs as a widget of its own.
    pub async fn matrix_open_modal_widget(
        &self,
        chat: ChatRef,
        opener_id: String,
        definition: String,
        client: WidgetClient,
        listener: Arc<dyn WidgetListener>,
    ) -> Result<Arc<WidgetSession>, CoreError> {
        let shared = self.shared.clone();
        runtime::run(async move {
            let network = shared.accounts.get(&chat.account_id)?;
            let run = matrix_of(&*network)?
                .open_modal_widget(&chat.id, &opener_id, &definition, client, Arc::new(Events(listener)))
                .await?;
            Ok(Arc::new(WidgetSession { run }))
        })
        .await
    }
}
