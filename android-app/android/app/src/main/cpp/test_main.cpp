// Desktop check of llm_core (not part of the APK): ./llm_test model.gguf [threads]
// Runs the app's kind of editing requests and prints answers and timings.
#include "llm_core.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>

static const char * SYSTEM =
    "Ты редактор русского текста. Тебе дают одно предложение из текста (с соседним контекстом) и голосовую команду пользователя.\n"
    "Применяй команду ТОЛЬКО к целевому предложению. Команда распознана из речи и может содержать ошибки распознавания — понимай смысл.\n"
    "Если пользователь просто диктует новый вариант («пусть будет …», «замени на …»), используй его, исправив пунктуацию и регистр.\n"
    "Если просит удалить предложение — верни пустой ответ.\n"
    "Верни ТОЛЬКО итоговый текст на месте целевого предложения: без кавычек, пояснений и комментариев.\n\n"
    "Примеры:\nЦЕЛЕВОЕ предложение: Вечером мы пошли в парк.\nКоманда пользователя: замени вечером на утром\nОтвет: Утром мы пошли в парк.\n\n"
    "ЦЕЛЕВОЕ предложение: Он был очень очень сильно уставшим после долгой и утомительной дороги домой.\nКоманда пользователя: сделай короче\n"
    "Ответ: Он очень устал после долгой дороги домой.";

struct Case { const char * target; const char * cmd; };
static const Case CASES[] = {
    { "Вечером мы пошли в парк.", "замени вечером на утром" },
    { "Мария медленно открыла дверь и вошла в тёмную комнату.", "замени Мария на Анна" },
    { "Дождь шёл весь день, и улицы были пустыми, потому что никто не хотел выходить из дома в такую погоду.", "сделай короче" },
    { "Он сказал что придёт завтро но так и не пришол.", "исправь ошибки" },
    { "Город спал.", "сделай описание более поэтичным" },
    { "Мы долго ждали поезд на холодном вокзале.", "переведи в настоящее время" },
};

int main(int argc, char ** argv) {
    llm::init("");
    std::string err;
    if (argc < 2) { puts("compiled ok"); return 0; }
    int threads = argc > 2 ? atoi(argv[2]) : 4;
    auto t0 = std::chrono::steady_clock::now();
    if (!llm::load(argv[1], threads, 2048, err)) { printf("load error: %s\n", err.c_str()); return 1; }
    auto ms = [](auto a) { return (long) std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - a).count(); };
    printf("model: %s, load %ld ms, %d threads\n", llm::model_desc().c_str(), ms(t0), threads);
    int empty = 0;
    for (const auto & c : CASES) {
        std::string prompt = std::string("Предыдущее предложение: (нет)\nЦЕЛЕВОЕ предложение: ") + c.target +
                             "\nСледующее предложение: (нет)\n\nКоманда пользователя: " + c.cmd;
        std::atomic<bool> cancel(false);
        auto t = std::chrono::steady_clock::now();
        std::string out = llm::generate(SYSTEM, prompt, 200, 0.2f, nullptr, cancel, err);
        printf("\n[%s] + «%s»\n  → %s   (%ld ms%s%s)\n", c.target, c.cmd, out.c_str(), ms(t), err.empty() ? "" : ", err=", err.c_str());
        if (out.empty()) empty++;
    }
    return empty ? 1 : 0;
}
