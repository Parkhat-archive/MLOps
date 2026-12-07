// Small single-request text generation wrapper around llama.cpp (no chat history).
#pragma once
#include <atomic>
#include <functional>
#include <string>

namespace llm {
void init(const std::string & backend_dir);          // load ggml CPU backend variants from this dir ("" = default)
bool load(const std::string & model_path, int n_threads, int n_ctx, std::string & err);
bool loaded();
void unload();
std::string model_desc();
// Returns the generated text; on_piece gets each new UTF-8-complete piece. Stops at EOG, max_tokens or cancel.
std::string generate(const std::string & system, const std::string & user, int max_tokens, float temp,
                     const std::function<void(const std::string &)> & on_piece, std::atomic<bool> & cancel,
                     std::string & err);
}
