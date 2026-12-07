#include "llm_core.h"
#include "common.h"
#include "chat.h"
#include "sampling.h"
#include "llama.h"
#include "ggml-backend.h"
#include <mutex>

namespace llm {
static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
static common_chat_templates_ptr g_tmpl;
static int g_n_ctx = 2048;
static std::mutex g_mu;
static std::vector<llama_token> g_cached;   // tokens currently in the KV cache (reused prefix = system prompt)

void init(const std::string & backend_dir) {
    static bool done = false;
    if (done) return;
    done = true;
    if (backend_dir.empty()) ggml_backend_load_all(); else ggml_backend_load_all_from_path(backend_dir.c_str());
    llama_backend_init();
}

bool loaded() { return g_model != nullptr; }

void unload() {
    std::lock_guard<std::mutex> lk(g_mu);
    g_tmpl.reset();
    g_cached.clear();
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

bool load(const std::string & path, int n_threads, int n_ctx, std::string & err) {
    unload();
    std::lock_guard<std::mutex> lk(g_mu);
    llama_model_params mp = llama_model_default_params();
    g_model = llama_model_load_from_file(path.c_str(), mp);
    if (!g_model) { err = "не удалось загрузить модель (файл повреждён или не хватает памяти)"; return false; }
    llama_context_params cp = llama_context_default_params();
    g_n_ctx = n_ctx;
    cp.n_ctx = n_ctx; cp.n_batch = 512; cp.n_ubatch = 512;
    cp.n_threads = n_threads; cp.n_threads_batch = n_threads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) { llama_model_free(g_model); g_model = nullptr; err = "не удалось создать контекст модели"; return false; }
    g_tmpl = common_chat_templates_init(g_model, "");
    return true;
}

std::string model_desc() {
    if (!g_model) return "";
    char buf[256]; llama_model_desc(g_model, buf, sizeof buf);
    return buf;
}

static std::string format_prompt(const std::string & system, const std::string & user) {
    std::vector<common_chat_msg> msgs(2);
    msgs[0].role = "system"; msgs[0].content = system;
    msgs[1].role = "user";   msgs[1].content = user;
    common_chat_templates_inputs in;
    in.messages = msgs;
    in.add_generation_prompt = true;
    in.enable_thinking = false;        // Qwen3-style models: answer directly
    try {
        in.use_jinja = true;
        return common_chat_templates_apply(g_tmpl.get(), in).prompt.str();
    } catch (...) {
        in.use_jinja = false;
        return common_chat_templates_apply(g_tmpl.get(), in).prompt.str();
    }
}

static size_t utf8_complete_len(const std::string & s) {   // length of the prefix that ends on a whole UTF-8 char
    size_t n = s.size(), i = n;
    int back = 0;
    while (i > 0 && back < 4) {
        unsigned char c = s[i - 1];
        if ((c & 0xC0) == 0x80) { i--; back++; continue; }
        int need = (c & 0x80) == 0 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 4;
        return (back + 1 >= need) ? n : i - 1;
    }
    return n;
}

std::string generate(const std::string & system, const std::string & user, int max_tokens, float temp,
                     const std::function<void(const std::string &)> & on_piece, std::atomic<bool> & cancel,
                     std::string & err) {
    std::lock_guard<std::mutex> lk(g_mu);
    if (!g_model || !g_ctx) { err = "модель не загружена"; return ""; }
    const std::string prompt = format_prompt(system, user);
    std::vector<llama_token> toks = common_tokenize(g_ctx, prompt, true, true);
    if ((int) toks.size() + max_tokens >= g_n_ctx) {
        int keep = g_n_ctx - max_tokens - 8;
        if (keep < 16) { err = "слишком длинный запрос"; return ""; }
        toks.erase(toks.begin(), toks.end() - keep);
    }
    // keep the common prefix (system prompt + examples) from the previous request, recompute the rest
    size_t keep = 0;
    while (keep < g_cached.size() && keep < toks.size() && g_cached[keep] == toks[keep]) keep++;
    if (keep == toks.size()) keep--;                      // the last token must be decoded to get logits
    llama_memory_t mem = llama_get_memory(g_ctx);
    if (keep == 0 || !llama_memory_seq_rm(mem, 0, (llama_pos) keep, -1)) { llama_memory_clear(mem, true); keep = 0; }
    g_cached.assign(toks.begin(), toks.begin() + keep);
    common_batch batch(g_ctx);
    const int B = 512;
    for (int i = (int) keep; i < (int) toks.size(); i += B) {
        if (cancel) { err = "отменено"; return ""; }
        batch.clear();
        int n = std::min(B, (int) toks.size() - i);
        for (int j = 0; j < n; j++) batch.add(toks[i + j], i + j, 0, i + j == (int) toks.size() - 1);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) { err = "ошибка обработки запроса"; llama_memory_clear(mem, true); g_cached.clear(); return ""; }
        g_cached.insert(g_cached.end(), toks.begin() + i, toks.begin() + i + n);
    }
    common_params_sampling sp;
    sp.temp = temp; sp.top_p = 0.9f; sp.top_k = 40;
    common_sampler * smpl = common_sampler_init(g_model, sp);
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::string out, pending;
    int pos = (int) toks.size();
    for (int t = 0; t < max_tokens && !cancel; t++) {
        llama_token id = common_sampler_sample(smpl, g_ctx, -1);
        common_sampler_accept(smpl, id, true);
        if (llama_vocab_is_eog(vocab, id)) break;
        pending += common_token_to_piece(g_ctx, id, false);
        size_t ok = utf8_complete_len(pending);
        if (ok) { std::string piece = pending.substr(0, ok); pending.erase(0, ok); out += piece; if (on_piece) on_piece(piece); }
        batch.clear();
        batch.add(id, pos++, 0, true);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) { err = "ошибка генерации"; break; }
        g_cached.push_back(id);
    }
    common_sampler_free(smpl);
    if (cancel && err.empty()) err = "отменено";
    return out;
}
}
