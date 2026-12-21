//! WhatsApp's custom chat lists ("Lists" in the phone app): labels of the `CUSTOM` list type in
//! the `regular` app-state collection, synced with the user's other devices. whatsapp-rust keeps
//! them (labels and which chats are in which); this reads and changes them.

use std::{
    collections::HashSet,
    sync::{LazyLock, Mutex},
};

use estuary_base::{api::types::ChatList, error::CoreError};
use tracing::warn;
use whatsapp_rust::{Jid, wacore::types::labels::ChatLabel, wacore_binary::JidExt as _};

use super::WhatsAppNetwork;

/// Accounts whose lists were fetched afresh this run (see [`WhatsAppNetwork::chat_lists_impl`]).
static REBUILT: LazyLock<Mutex<HashSet<String>>> = LazyLock::new(Default::default);

/// How many colours WhatsApp has for lists (it cycles through them as lists are made).
const LIST_COLORS: i32 = 20;

fn failed<E: std::fmt::Display>(action: &'static str) -> impl Fn(E) -> CoreError {
    move |e| CoreError::network(format!("{action}: {e}"))
}

impl WhatsAppNetwork {
    /// The user's custom lists, in their order, with their chats.
    pub(crate) async fn chat_lists_impl(&self) -> Result<Vec<ChatList>, CoreError> {
        let client = self.client()?;
        let labels = client.labels();
        let mut view = labels.view().await.map_err(failed("cannot read your lists"))?;
        // Linked before whatsapp-rust kept lists: fetch them from WhatsApp once.
        let account = self.handle.id().to_string();
        let first = !view.is_synced()
            && REBUILT
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .insert(account);
        if first {
            match labels.rebuild().await {
                Ok(rebuilt) => view = rebuilt.view,
                Err(e) => warn!("cannot fetch your WhatsApp lists: {e}"),
            }
        }
        let mut custom: Vec<&ChatLabel> = view.labels.iter().filter(|l| l.is_custom()).collect();
        custom.sort_by_key(|l| (l.order_index.unwrap_or(i32::MAX), l.name.to_lowercase()));
        let mut lists = Vec::with_capacity(custom.len());
        for label in custom {
            let mut chat_ids = Vec::new();
            for jid in view.chats_for_label(&label.id) {
                match self.chat_id_of(jid).await {
                    Ok(id) => chat_ids.push(id),
                    Err(e) => warn!("cannot place a chat of a WhatsApp list: {e}"),
                }
            }
            lists.push(ChatList {
                account_id: self.handle.id().to_string(),
                id: label.id.clone(),
                name: label.name.clone(),
                chat_ids,
            });
        }
        Ok(lists)
    }

    /// Our id of a chat as a list names it (a group, or a person by phone number or LID).
    pub(crate) async fn chat_id_of(&self, jid: &Jid) -> Result<String, CoreError> {
        let jid = jid.to_non_ad();
        if jid.is_group() {
            Ok(jid.to_string())
        } else {
            self.identity(&jid, None).await
        }
    }

    /// Makes a custom list as the phone app does: the next free label id, after the last list,
    /// in the next colour.
    pub(crate) async fn create_chat_list_impl(&self, name: &str) -> Result<String, CoreError> {
        let client = self.client()?;
        let view = client
            .labels()
            .view()
            .await
            .map_err(failed("cannot read your lists"))?;
        let next_id = view
            .labels
            .iter()
            .filter_map(|l| l.id.parse::<i64>().ok())
            .max()
            .unwrap_or(0)
            + 1;
        let order = view
            .labels
            .iter()
            .filter_map(|l| l.order_index)
            .max()
            .map_or(0, |o| o + 1);
        let color = i32::try_from(view.labels.len()).unwrap_or(0) % LIST_COLORS;
        let id = next_id.to_string();
        let mut label = ChatLabel::custom(id.clone(), name);
        label.color = Some(color);
        label.order_index = Some(order);
        client
            .labels()
            .guard()
            .map_err(failed("cannot make the list"))?
            .write_label(&label)
            .await
            .map_err(failed("cannot make the list"))?;
        Ok(id)
    }

    /// Renames a custom list, keeping its colour and place.
    pub(crate) async fn rename_chat_list_impl(&self, list_id: &str, name: &str) -> Result<(), CoreError> {
        let client = self.client()?;
        let view = client
            .labels()
            .view()
            .await
            .map_err(failed("cannot read your lists"))?;
        let mut label = view
            .label(list_id)
            .filter(|l| l.is_custom())
            .cloned()
            .ok_or_else(|| CoreError::not_found("that list"))?;
        // The whole definition goes back, so what else the phone set on it stays.
        label.name = name.to_owned();
        client
            .labels()
            .guard()
            .map_err(failed("cannot rename the list"))?
            .write_label(&label)
            .await
            .map(drop)
            .map_err(failed("cannot rename the list"))
    }

    pub(crate) async fn delete_chat_list_impl(&self, list_id: &str) -> Result<(), CoreError> {
        self.client()?
            .labels()
            .delete_label(list_id)
            .await
            .map_err(failed("cannot delete the list"))
    }

    pub(crate) async fn set_in_chat_list_impl(
        &self,
        list_id: &str,
        chat_id: &str,
        member: bool,
    ) -> Result<(), CoreError> {
        let jid: Jid = chat_id
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id {chat_id}: {e}")))?;
        let client = self.client()?;
        let labels = client.labels();
        let result = if member {
            labels.add_chat_label(list_id, &jid).await
        } else {
            labels.remove_chat_label(list_id, &jid).await
        };
        result.map_err(failed("cannot change the list"))
    }
}

