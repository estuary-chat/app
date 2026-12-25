//! Browsing a WhatsApp community: all of its groups, including ones the user isn't in.

use std::sync::{Arc, Weak};

use async_trait::async_trait;
use futures_util::stream::BoxStream;
use tokio::sync::watch;
use whatsapp_rust::Jid;

use super::{WhatsAppNetwork, chat_summary};
use estuary_base::{
    api::types::{ChatRef, ChatSummary, Membership, NetworkKind, SpaceChild, SpaceChildren},
    error::CoreError,
    networks::NetworkSpaceView,
    util::watch_stream,
};

/// One of a community's groups, however it was listed.
struct Listed {
    id: String,
    subject: String,
    members: Option<u32>,
    announcements: bool,
}

/// The community's groups through the classic group query (`w:g2` `sub_groups`), which lists
/// the ones we're not in too.
async fn classic_subgroups(
    client: &whatsapp_rust::prelude::Client,
    community: &Jid,
) -> Result<Vec<Listed>, CoreError> {
    use whatsapp_rust::{NodeBuilder, request::InfoQuery, wacore_binary::NodeContent};
    let query = InfoQuery::get(
        "w:g2",
        community.clone(),
        Some(NodeContent::Nodes(vec![
            NodeBuilder::new("sub_groups").build(),
        ])),
    );
    let response = client
        .send_iq(query)
        .await
        .map_err(|e| CoreError::network(format!("the group query failed: {e}")))?;
    let list = response
        .get()
        .get_optional_child("sub_groups")
        .ok_or_else(|| CoreError::network("the group query returned no groups"))?;
    let mut groups = Vec::new();
    for child in list.children().unwrap_or(&[]) {
        if &*child.tag != "group" {
            continue;
        }
        let mut attrs = child.attrs();
        let Some(id) = attrs.optional_string("id").map(|id| id.into_owned()) else {
            continue;
        };
        let id = if id.contains('@') {
            id
        } else {
            format!("{id}@g.us")
        };
        groups.push(Listed {
            id,
            subject: attrs
                .optional_string("subject")
                .map(|s| s.into_owned())
                .unwrap_or_default(),
            members: attrs
                .optional_string("size")
                .and_then(|size| size.parse().ok()),
            announcements: child.get_optional_child("default_sub_group").is_some(),
        });
    }
    Ok(groups)
}

pub(super) struct CommunityView {
    network: Weak<WhatsAppNetwork>,
    community: Jid,
    children: watch::Sender<SpaceChildren>,
}

impl CommunityView {
    pub(super) async fn open(
        network: &Arc<WhatsAppNetwork>,
        community: Jid,
    ) -> Result<Arc<Self>, CoreError> {
        let view = Arc::new(Self {
            network: Arc::downgrade(network),
            community,
            children: watch::channel(SpaceChildren {
                children: Vec::new(),
                loading: true,
                complete: false,
            })
            .0,
        });
        view.refresh().await?;
        Ok(view)
    }

    fn network(&self) -> Result<Arc<WhatsAppNetwork>, CoreError> {
        self.network
            .upgrade()
            .ok_or_else(|| CoreError::not_signed_in("the WhatsApp account is gone"))
    }

    /// Lists the community's groups, marking the ones we're in.
    async fn refresh(&self) -> Result<(), CoreError> {
        let network = self.network()?;
        let client = network.client()?;
        // The GraphQL listing first; WhatsApp sometimes refuses it, so then the classic group
        // query, and at worst the groups we know we're in.
        let groups: Vec<Listed> = match client.community().get_subgroups(&self.community).await {
            Ok(groups) => groups
                .into_iter()
                .map(|g| Listed {
                    id: g.id.to_string(),
                    subject: g.subject,
                    members: g.participant_count,
                    announcements: g.is_default_sub_group,
                })
                .collect(),
            Err(e) => {
                tracing::warn!("cannot list a WhatsApp community's groups (GraphQL): {e}");
                match classic_subgroups(&client, &self.community).await {
                    Ok(groups) => groups,
                    Err(e) => {
                        tracing::warn!("cannot list a WhatsApp community's groups: {e}");
                        network
                            .store
                            .groups_in(&self.community.to_string())
                            .await?
                            .into_iter()
                            .map(|(id, name)| Listed {
                                id,
                                subject: name.unwrap_or_default(),
                                members: None,
                                announcements: false,
                            })
                            .collect()
                    }
                }
            }
        };
        // The listings leave out the size of groups we're not in; one count query fills it in.
        let mut groups = groups;
        if groups.iter().any(|g| g.members.is_none_or(|n| n == 0)) {
            match client
                .community()
                .get_subgroup_participant_counts(&self.community)
                .await
            {
                Ok(counts) => {
                    for group in &mut groups {
                        if group.members.is_none_or(|n| n == 0)
                            && let Some((_, count)) =
                                counts.iter().find(|(jid, _)| jid.to_string() == group.id)
                        {
                            group.members = Some(*count);
                        }
                    }
                }
                Err(e) => tracing::warn!("cannot count a WhatsApp community's group members: {e}"),
            }
        }
        let mut children = Vec::with_capacity(groups.len());
        for group in groups {
            let id = group.id.clone();
            let listed = network.joined_groups().contains(&id);
            let joined = match network.store.chat(&id).await? {
                Some(chat) => !chat.has_left && (listed || chat.latest.is_some()),
                None => listed,
            };
            children.push(SpaceChild {
                chat: ChatRef {
                    account_id: network.handle.id().to_string(),
                    network: NetworkKind::WhatsApp,
                    id,
                },
                name: if group.subject.is_empty() {
                    "WhatsApp group".to_owned()
                } else {
                    group.subject
                },
                topic: group.announcements.then(|| "Announcements".to_owned()),
                avatar_url: Some(group.id.clone()),
                member_count: group.members.map_or(0, u64::from),
                is_space: false,
                suggested: false,
                children_count: 0,
                membership: if joined {
                    Membership::Joined
                } else {
                    Membership::NotJoined
                },
            });
        }
        tracing::info!(
            groups = children.len(),
            joined = children
                .iter()
                .filter(|c| c.membership == Membership::Joined)
                .count(),
            "listed a WhatsApp community's groups"
        );
        // Announcements first, then by name.
        children.sort_by(|a, b| {
            b.topic
                .is_some()
                .cmp(&a.topic.is_some())
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        self.children.send_replace(SpaceChildren {
            children,
            loading: false,
            complete: true,
        });
        Ok(())
    }
}

#[async_trait]
impl NetworkSpaceView for CommunityView {
    fn subscribe(&self) -> BoxStream<'static, SpaceChildren> {
        watch_stream(self.children.subscribe())
    }

    async fn load_more(&self) -> Result<(), CoreError> {
        Ok(())
    }

    async fn join(&self, chat_id: &str) -> Result<ChatSummary, CoreError> {
        let network = self.network()?;
        let client = network.client()?;
        let group: Jid = chat_id
            .parse()
            .map_err(|e| CoreError::invalid_argument(format!("bad group id: {e}")))?;
        let metadata = client
            .community()
            .join_subgroup(self.community.clone(), group.clone())
            .await
            .map_err(|e| CoreError::network(format!("cannot join the group: {e}")))?;
        network
            .joined_group(
                chat_id,
                metadata.subject.as_deref().unwrap_or(""),
                Some(&self.community.to_string()),
            )
            .await?;
        let _ = self.refresh().await;
        let row = network
            .store
            .chat(chat_id)
            .await?
            .ok_or_else(|| CoreError::storage("the joined group disappeared"))?;
        Ok(chat_summary(network.handle.id(), row))
    }
}
