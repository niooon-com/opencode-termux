package com.niooon.opencodetermux.chat;

import android.content.Context;
import android.text.method.LinkMovementMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.niooon.opencodetermux.R;

import java.util.ArrayList;
import java.util.List;

import io.noties.markwon.Markwon;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.linkify.LinkifyPlugin;

/**
 * Renders user and assistant messages. Assistant replies are rendered as Markdown.
 */
public final class ChatAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    private static final int TYPE_USER = 0;
    private static final int TYPE_ASSISTANT = 1;

    private final Markwon markwon;
    private final List<ChatMessage> messages = new ArrayList<>();

    public ChatAdapter(Context context) {
        markwon = Markwon.builder(context)
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(LinkifyPlugin.create())
                .build();
    }

    public void setMessages(List<ChatMessage> items) {
        messages.clear();
        if (items != null) {
            messages.addAll(items);
        }
        notifyDataSetChanged();
    }

    public List<ChatMessage> getMessages() {
        return new ArrayList<>(messages);
    }

    @Override
    public int getItemViewType(int position) {
        return messages.get(position).role == ChatMessage.ROLE_USER ? TYPE_USER : TYPE_ASSISTANT;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_USER) {
            return new UserViewHolder(inflater.inflate(R.layout.item_chat_user, parent, false));
        }
        return new AssistantViewHolder(inflater.inflate(R.layout.item_chat_assistant, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        ChatMessage message = messages.get(position);
        if (holder instanceof UserViewHolder) {
            ((UserViewHolder) holder).bind(message);
        } else {
            ((AssistantViewHolder) holder).bind(message);
        }
    }

    @Override
    public int getItemCount() {
        return messages.size();
    }

    private final class UserViewHolder extends RecyclerView.ViewHolder {
        private final TextView text;

        UserViewHolder(View itemView) {
            super(itemView);
            text = itemView.findViewById(R.id.message_text);
        }

        void bind(ChatMessage message) {
            text.setText(message.text);
        }
    }

    private final class AssistantViewHolder extends RecyclerView.ViewHolder {
        private final TextView text;

        AssistantViewHolder(View itemView) {
            super(itemView);
            text = itemView.findViewById(R.id.message_text);
        }

        void bind(ChatMessage message) {
            Context context = itemView.getContext();
            text.setMovementMethod(LinkMovementMethod.getInstance());
            if (message.pending) {
                text.setTextColor(ContextCompat.getColor(context, R.color.chat_text_muted));
                text.setText("Thinking…");
            } else if (message.error) {
                text.setTextColor(ContextCompat.getColor(context, R.color.chat_error));
                text.setText(message.text);
            } else {
                text.setTextColor(ContextCompat.getColor(context, R.color.chat_text));
                markwon.setMarkdown(text, message.text);
            }
        }
    }
}
