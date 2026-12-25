//! WhatsApp privacy settings and blocked contacts, read receipts and typing, chats marked
//! unread, starred messages, deleting for oneself, and a chat's gallery.

use whatsapp_rust::{
    Jid,
    wacore::iq::privacy::{PrivacyCategory, PrivacyValue},
    wacore_binary::JidExt,
};

use super::{WhatsAppNetwork, convert};
use estuary_base::{
    api::types::{
        AccountPrefs, BlockedPerson, GalleryItem, GalleryKind, GalleryPage, PrivacyChoice,
        PrivacyKey, PrivacySetting,
    },
    error::CoreError,
};

const META_TYPING: &str = "send_typing";
const META_RECEIPTS: &str = "send_read_receipts";

fn failed<E: std::fmt::Display>(action: &'static str) -> impl Fn(E) -> CoreError {
    move |e| CoreError::network(format!("{action}: {e}"))
}

fn category(key: PrivacyKey) -> PrivacyCategory {
    match key {
        PrivacyKey::LastSeen => PrivacyCategory::Last,
        PrivacyKey::Online => PrivacyCategory::Online,
        PrivacyKey::ProfilePhoto => PrivacyCategory::Profile,
        PrivacyKey::About => PrivacyCategory::Status,
        PrivacyKey::Groups => PrivacyCategory::GroupAdd,
        PrivacyKey::ReadReceipts => PrivacyCategory::ReadReceipts,
        PrivacyKey::Calls => PrivacyCategory::CallAdd,
    }
}

/// The choices WhatsApp offers for each setting.
fn options(key: PrivacyKey) -> Vec<PrivacyChoice> {
    use PrivacyChoice::*;
    match key {
        PrivacyKey::LastSeen | PrivacyKey::ProfilePhoto | PrivacyKey::About => {
            vec![Everyone, Contacts, ContactsExcept, Nobody]
        }
        PrivacyKey::Online => vec![Everyone, MatchLastSeen],
        PrivacyKey::Groups => vec![Everyone, Contacts, ContactsExcept],
        PrivacyKey::ReadReceipts => vec![On, Off],
        PrivacyKey::Calls => vec![Everyone, Known],
    }
}

fn choice(key: PrivacyKey, value: &PrivacyValue) -> PrivacyChoice {
    let read_receipts = key == PrivacyKey::ReadReceipts;
    match value {
        PrivacyValue::All if read_receipts => PrivacyChoice::On,
        PrivacyValue::None if read_receipts => PrivacyChoice::Off,
        PrivacyValue::All => PrivacyChoice::Everyone,
        PrivacyValue::Contacts => PrivacyChoice::Contacts,
        PrivacyValue::ContactBlacklist => PrivacyChoice::ContactsExcept,
        PrivacyValue::None => PrivacyChoice::Nobody,
        PrivacyValue::MatchLastSeen => PrivacyChoice::MatchLastSeen,
        PrivacyValue::Known => PrivacyChoice::Known,
        _ => PrivacyChoice::Unknown,
    }
}

fn wire_value(value: PrivacyChoice) -> Result<PrivacyValue, CoreError> {
    Ok(match value {
        PrivacyChoice::Everyone | PrivacyChoice::On => PrivacyValue::All,
        PrivacyChoice::Contacts => PrivacyValue::Contacts,
        PrivacyChoice::ContactsExcept => PrivacyValue::ContactBlacklist,
        PrivacyChoice::Nobody | PrivacyChoice::Off => PrivacyValue::None,
        PrivacyChoice::MatchLastSeen => PrivacyValue::MatchLastSeen,
        PrivacyChoice::Known => PrivacyValue::Known,
        PrivacyChoice::Unknown => return Err(CoreError::invalid_argument("not a choice")),
    })
}

const KEYS: [PrivacyKey; 7] = [
    PrivacyKey::LastSeen,
    PrivacyKey::Online,
    PrivacyKey::ProfilePhoto,
    PrivacyKey::About,
    PrivacyKey::Groups,
    PrivacyKey::ReadReceipts,
    PrivacyKey::Calls,
];

impl WhatsAppNetwork {
    pub(crate) async fn privacy_impl(&self) -> Result<Vec<PrivacySetting>, CoreError> {
        let settings = self
            .client()?
            .fetch_privacy_settings()
            .await
            .map_err(failed("cannot read your privacy settings"))?;
        Ok(KEYS
            .into_iter()
            .filter_map(|key| {
                let setting = settings.get(&category(key))?;
                Some(PrivacySetting {
                    key,
                    value: choice(key, &setting.value),
                    options: options(key),
                })
            })
            .collect())
    }

    pub(crate) async fn set_privacy_impl(
        &self,
        key: PrivacyKey,
        value: PrivacyChoice,
    ) -> Result<(), CoreError> {
        if !options(key).contains(&value) {
            return Err(CoreError::invalid_argument("not a choice for that setting"));
        }
        self.client()?
            .set_privacy_setting(category(key), wire_value(value)?)
            .await
            .map(drop)
            .map_err(failed("cannot change the setting"))?;
        if key == PrivacyKey::ReadReceipts {
            let on = if value == PrivacyChoice::On { "1" } else { "0" };
            self.store.set_meta(META_RECEIPTS, on.to_owned()).await?;
        }
        Ok(())
    }

    pub(crate) async fn blocked_impl(&self) -> Result<Vec<BlockedPerson>, CoreError> {
        let list = self
            .client()?
            .blocking()
            .get_blocklist()
            .await
            .map_err(failed("cannot read your blocked contacts"))?;
        let mut people = Vec::new();
        for entry in list {
            let id = entry.jid.to_string();
            let name = self.store.contact_name(&id).await.ok().flatten();
            people.push(BlockedPerson { user_id: id, name });
        }
        Ok(people)
    }

    pub(crate) async fn prefs_impl(&self) -> Result<AccountPrefs, CoreError> {
        let on = |v: Option<String>| v.as_deref() != Some("0");
        Ok(AccountPrefs {
            send_read_receipts: on(self.store.meta(META_RECEIPTS).await?),
            send_typing: on(self.store.meta(META_TYPING).await?),
        })
    }

    /// Typing is up to this app; read receipts are a WhatsApp privacy setting.
    pub(crate) async fn set_prefs_impl(&self, prefs: AccountPrefs) -> Result<(), CoreError> {
        let current = self.prefs_impl().await?;
        if current.send_read_receipts != prefs.send_read_receipts {
            let value = if prefs.send_read_receipts {
                PrivacyChoice::On
            } else {
                PrivacyChoice::Off
            };
            self.set_privacy_impl(PrivacyKey::ReadReceipts, value)
                .await?;
        }
        let typing = if prefs.send_typing { "1" } else { "0" };
        self.store.set_meta(META_TYPING, typing.to_owned()).await
    }

    pub(crate) async fn sends_typing(&self) -> bool {
        self.store.meta(META_TYPING).await.ok().flatten().as_deref() != Some("0")
    }

    pub(crate) async fn set_marked_unread_impl(
        &self,
        chat: &str,
        unread: bool,
    ) -> Result<(), CoreError> {
        let jid: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        self.client()?
            .chat_actions()
            .mark_chat_as_read(&jid, !unread, None)
            .await
            .map_err(failed("cannot mark the chat"))?;
        self.store.set_marked_unread(chat, unread).await
    }

    /// The message's chat, sender (in groups) and whether it is the user's.
    pub(crate) async fn key_parts(&self, chat: &str, id: &str) -> Result<(Jid, Option<Jid>, bool), CoreError> {
        // (A group message from someone else names its sender; ours and direct chats' don't.)
        let quoted = self
            .store
            .quoted(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        let to: Jid = chat
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad chat id: {e}")))?;
        let participant = (to.is_group() && !quoted.from_me)
            .then(|| quoted.wire_sender.parse::<Jid>().ok())
            .flatten();
        Ok((to, participant, quoted.from_me))
    }

    pub(crate) async fn star_impl(
        &self,
        chat: &str,
        id: &str,
        starred: bool,
    ) -> Result<(), CoreError> {
        let (to, participant, from_me) = self.key_parts(chat, id).await?;
        let target = message_ref(&to, id, participant.as_ref(), from_me)?;
        let client = self.client()?;
        let actions = client.chat_actions();
        let result = if starred {
            actions.star_message(&target).await
        } else {
            actions.unstar_message(&target).await
        };
        result.map_err(failed("cannot star it on the phone"))
    }

    /// Deletes it here and on the user's other devices (not for the others in the chat).
    pub(crate) async fn delete_for_me_impl(&self, chat: &str, id: &str) -> Result<bool, CoreError> {
        let (to, participant, from_me) = self.key_parts(chat, id).await?;
        let target = message_ref(&to, id, participant.as_ref(), from_me)?;
        self.client()?
            .chat_actions()
            .delete_message_for_me(&target, true, None)
            .await
            .map_err(failed("cannot delete it"))?;
        self.store.delete_message(chat, id).await?;
        Ok(true)
    }

    /// A member's profile: name, number, About and whether they're blocked.
    pub(crate) async fn user_info_impl(
        &self,
        chat: &str,
        user_id: &str,
    ) -> Result<estuary_base::api::types::UserInfo, CoreError> {
        let phone = self.store.phone_of(user_id).await?;
        let jid: Jid = match &phone {
            Some(digits) => format!("{digits}@s.whatsapp.net").parse(),
            None => user_id.parse(),
        }
        .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp id: {e}")))?;
        let client = self.client()?;
        let info = client
            .contacts()
            .get_user_info(std::slice::from_ref(&jid))
            .await
            .ok()
            .and_then(|mut infos| infos.drain().next().map(|(_, info)| info));
        let username = info
            .as_ref()
            .and_then(|info| info.username.as_ref())
            .map(ToString::to_string);
        let is_business = info.as_ref().is_some_and(|info| info.is_business);
        let about = info
            .and_then(|info| info.status)
            .filter(|s| !s.trim().is_empty());
        let is_blocked = client.blocking().is_blocked(&jid).await.unwrap_or(false);
        let business = if is_business {
            match client.get_business_profile(&jid).await {
                Ok(profile) => profile.map(business_info),
                Err(e) => {
                    tracing::warn!("cannot read a WhatsApp business profile: {e}");
                    None
                }
            }
        } else {
            None
        };
        // Their role in a group, if it was opened from one. The member list and the timeline
        // may name them by different forms (phone number, LID).
        let forms = self.store.forms_of(user_id).await.unwrap_or_default();
        let role = match self.chat_members_impl(chat).await {
            Ok(members) => members
                .into_iter()
                .find(|m| m.user_id == user_id || forms.contains(&m.user_id))
                .map(|m| m.role),
            Err(_) => None,
        };
        Ok(estuary_base::api::types::UserInfo {
            user_id: user_id.to_owned(),
            name: self.store.contact_name(user_id).await.ok().flatten(),
            avatar_url: None,
            about,
            phone: phone.map(|d| format!("+{d}")),
            username,
            role,
            level: None,
            is_blocked,
            business,
            is_contact: self.store.is_saved_contact(user_id).await.unwrap_or(false),
        })
    }

    /// The 60-digit security code of the user's chat with `user_id`, to compare with theirs
    /// (WhatsApp's "Verify security code"): grouped in fives, as the phone shows it. The phone
    /// number form when their number is known (what WhatsApp's apps show for contacts), else
    /// the LID form.
    pub async fn security_code_impl(&self, user_id: &str) -> Result<String, CoreError> {
        use whatsapp_rust::SecurityCodeVersion;
        let (jid, version) = match self.store.phone_of(user_id).await? {
            Some(digits) => (format!("{digits}@s.whatsapp.net"), SecurityCodeVersion::V3),
            None => (user_id.to_owned(), SecurityCodeVersion::V4),
        };
        let jid: Jid = jid
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp id: {e}")))?;
        let code = self
            .client()?
            .signal()
            .security_code(&jid, version)
            .await
            .map_err(failed("cannot work out the security code"))?;
        let digits: Vec<char> = code.chars().collect();
        Ok(digits
            .chunks(5)
            .map(|five| five.iter().collect::<String>())
            .collect::<Vec<_>>()
            .join(" "))
    }

    /// Joins the group that message `id` of `chat` invites to (WhatsApp's invite card) and
    /// returns it.
    pub async fn accept_invite_impl(
        &self,
        chat: &str,
        id: &str,
    ) -> Result<estuary_base::api::types::ChatSummary, CoreError> {
        use super::messages::StoredBody;
        use whatsapp_rust::wacore::iq::groups::JoinGroupResult;
        let quoted = self
            .store
            .quoted(chat, id)
            .await?
            .ok_or_else(|| CoreError::not_found("that message"))?;
        let StoredBody::GroupInvite {
            group,
            name,
            code,
            expiration,
            ..
        } = quoted.body
        else {
            return Err(CoreError::invalid_argument("that message isn't a group invite"));
        };
        if quoted.from_me {
            return Err(CoreError::invalid_argument("that's an invite you sent"));
        }
        // Already in it: just the group.
        if let Some(row) = self.store.chat(&group).await?.filter(|row| !row.has_left) {
            return Ok(super::chat_summary(self.handle.id(), row));
        }
        let parse = |jid: &str| {
            jid.parse::<Jid>()
                .map_err(|e| CoreError::invalid_argument(format!("bad id in the invite: {e}")))
        };
        let (group_jid, admin) = (parse(&group)?, parse(&quoted.wire_sender)?);
        let joined = self
            .client()?
            .groups()
            .join_with_invite_v4(group_jid, &code, expiration, admin)
            .await
            .map_err(|e| CoreError::network(format!("cannot join the group: {e}")))?;
        let jid = match joined {
            JoinGroupResult::Joined(jid) => jid.to_non_ad().to_string(),
            JoinGroupResult::PendingApproval(_) => {
                return Err(CoreError::not_found(
                    "asked to join: an admin of the group has to approve you",
                ));
            }
        };
        self.joined_group(&jid, &name, None).await?;
        let row = self
            .store
            .chat(&jid)
            .await?
            .ok_or_else(|| CoreError::storage("the joined group disappeared"))?;
        Ok(super::chat_summary(self.handle.id(), row))
    }

    /// Saves `user_id` in the user's contacts as `name` (on the phone too), or renames them.
    pub async fn save_contact_impl(&self, user_id: &str, name: &str) -> Result<(), CoreError> {
        let name = name.trim();
        if name.is_empty() {
            return Err(CoreError::invalid_argument("the name is empty"));
        }
        let digits = self.store.phone_of(user_id).await?.ok_or_else(|| {
            CoreError::not_found("their phone number isn't known yet, so they can't be saved")
        })?;
        let jid: Jid = format!("{digits}@s.whatsapp.net")
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("not a WhatsApp number: {e}")))?;
        let first = name.split_whitespace().next().map(ToOwned::to_owned);
        self.client()?
            .chat_actions()
            .save_contact(&jid, Some(name.to_owned()), first, true)
            .await
            .map_err(failed("cannot save the contact"))?;
        self.store
            .set_contact(user_id, Some(name.to_owned()), None)
            .await
    }

    /// The direct chat with a group member, by their phone number.
    pub(crate) async fn open_direct_impl(
        &self,
        user_id: &str,
    ) -> Result<estuary_base::api::types::ChatSummary, CoreError> {
        use estuary_base::networks::Network as _;
        let digits = self.store.phone_of(user_id).await?.ok_or_else(|| {
            CoreError::not_found("their phone number isn't known yet, so they can't be messaged")
        })?;
        self.start_chat(&format!("+{digits}")).await
    }

    pub(crate) async fn gallery_impl(
        &self,
        chat: &str,
        kind: GalleryKind,
        from: Option<String>,
        limit: u32,
    ) -> Result<GalleryPage, CoreError> {
        let before = from.and_then(|f| f.parse::<i64>().ok());
        let rows = self.store.gallery(chat, kind, before, limit).await?;
        let next = (rows.len() >= limit as usize)
            .then(|| rows.last().map(|r| r.timestamp_ms.to_string()))
            .flatten();
        let items = rows
            .into_iter()
            .map(|row| GalleryItem {
                sender_name: (!row.from_me).then(|| {
                    row.sender_name.clone().unwrap_or_else(|| {
                        super::person_label(row.sender_phone.as_deref(), &row.sender)
                    })
                }),
                is_own: row.from_me,
                timestamp_ms: u64::try_from(row.timestamp_ms).unwrap_or(0),
                body: convert::message_body(&row.body, Some((chat, &row.id))),
                event_id: row.id,
            })
            .collect();
        Ok(GalleryPage { items, next })
    }
}

/// whatsapp-rust's reference to a stored message: its chat, id, and sender (group messages of
/// others).
/// What Estuary shows of a business profile; empty fields left out.
fn business_info(profile: whatsapp_rust::wacore::iq::business::BusinessProfile) -> estuary_base::api::types::BusinessInfo {
    let text = |s: &str| Some(s.trim().to_owned()).filter(|s| !s.is_empty());
    estuary_base::api::types::BusinessInfo {
        category: profile.categories.first().and_then(|c| text(&c.name)),
        description: text(&profile.description),
        email: profile.email.as_deref().and_then(text),
        website: profile.website.first().and_then(|w| text(w)),
        address: profile.address.as_deref().and_then(text),
    }
}

pub(crate) fn message_ref<'a>(
    chat: &'a Jid,
    id: &str,
    sender: Option<&'a Jid>,
    from_me: bool,
) -> Result<whatsapp_rust::MessageRef<'a>, CoreError> {
    whatsapp_rust::MessageRef::new(chat, super::message_id(id)?, sender, from_me)
        .map_err(|e| CoreError::invalid_argument(format!("cannot address that message: {e}")))
}
