#include "../lib/src/main/cpp/ai_chat.cpp"
#include <iostream>
using Text = std::basic_string<jchar>;
Text output;
void *JNIEnv::FindClass(const char*) {return this;}
int JNIEnv::ThrowNew(void*,const char* msg) {std::cerr << msg; std::exit(12);}
const jchar *JNIEnv::GetStringChars(jstring s,void*) {return static_cast<Text*>(s)->data();}
int JNIEnv::GetStringLength(jstring s) {return static_cast<Text*>(s)->size();}
void JNIEnv::ReleaseStringChars(jstring,const jchar*) {}
jstring JNIEnv::NewString(const jchar*p,int n) {output.assign(p,n);return &output;}
extern "C" int __android_log_write(int,const char*,const char*) {return 0;}
#define ENGINE(f) Java_com_arm_aichat_internal_InferenceEngineImpl_##f
Text input(const std::string &s) {
    auto u = pocketai::utf8_to_utf16(s);
    return Text(u.begin(),u.end());
}
int main() {
    JNIEnv env;
    llama_backend_init();
    ENGINE(configureNative)(&env,nullptr,4,2048,128,0,false,0);
    auto path = input("model.gguf");
    if (ENGINE(load)(&env,nullptr,&path)) return 2;
    if (ENGINE(prepare)(&env,nullptr)) return 3;
    auto sys = input("Tu es PocketAI. Réponds en français.");
    if (ENGINE(processSystemPrompt)(&env,nullptr,&sys)) {
        try { format_message("system",java_text(&env,&sys),false); }
        catch (const std::exception &e) { std::cerr << "System template error: " << e.what() << std::endl; }
        return 4;
    }
    int passed=0;
    for (auto q : {"Calcule 2 + 2. Réponds uniquement par le nombre obtenu.",
                   "Ajoute 1 au résultat précédent. Réponds uniquement par le nombre obtenu."}) {
        auto prompt = input(q);
        if (ENGINE(processUserPrompt)(&env,nullptr,&prompt,192)) return 5;
        std::string answer;
        while (auto s=ENGINE(generateNextToken)(&env,nullptr)) answer += java_text(&env,s);
        auto end = answer.rfind("</think>");
        if(end!=std::string::npos) answer.erase(0,end+8);
        const auto first=answer.find_first_not_of(" \r\n\t");
        bool valid=first!=std::string::npos && answer[first]=='4'+passed &&
            answer.find_first_not_of(". \r\t\n",first+1)==std::string::npos;
        std::cout << "SMOKE turn=" << passed+1 << " valid=" << valid
                  << " tokens=" << budget.produced << std::endl;
        if(!valid) return 6;
        ++passed;
    }
    free_model();
    llama_backend_free();
}
