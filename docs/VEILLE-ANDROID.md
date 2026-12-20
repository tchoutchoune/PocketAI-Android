# Veille PocketAI — 21 décembre 2026

Objectif : exécuter des GGUF plus volumineux sur Android, sans sacrifier la
stabilité, la qualité des réponses, ni obliger à retélécharger les poids.

| Projet amont | Décision |
| --- | --- |
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | Moteur GGUF conservé et épinglé. [Décodage spéculatif](https://github.com/ggml-org/llama.cpp/blob/master/docs/speculative.md) : évaluer d’abord les n-grammes sans second modèle, surtout sur code répétitif ; ne pas supposer un gain sur Adreno ni une baisse de RAM. |
| [Arm KleidiAI](https://github.com/ARM-software/kleidiai) | Déjà activé à la compilation ARM64 via llama.cpp. Les noyaux effectivement utilisés dépendent du CPU, du format de tenseur et de la forme des opérations ; pas de gain automatique garanti. [Build llama.cpp](https://github.com/ggml-org/llama.cpp/blob/master/docs/build.md). |
| [Perfetto](https://github.com/google/perfetto) | Intégré en 4.5.2 Test via [ATrace](https://perfetto.dev/docs/data-sources/atrace) déjà fourni par Android. Aucune bibliothèque ajoutée. |
| [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) et [MLC LLM](https://github.com/mlc-ai/mlc-llm) | Pistes pour un moteur optionnel. Leur chaîne de modèles n’est pas un remplacement direct de la bibliothèque de GGUF existants. Ne pas les embarquer avant mesures Android et validation des artefacts/licences. |
| [whisper.cpp](https://github.com/ggml-org/whisper.cpp) | Candidat de transcription locale. À isoler du chargement LLM si intégré pour ne pas additionner deux gros modèles en RAM. Non inclus dans ce lot. |

## Utiliser le diagnostic

Le journal local trace des instantanés au début du déchargement, après
déchargement et vérification du budget, puis quand le modèle est prêt. Le
déchargement manuel est également mesuré. Les nombres sont ceux du processus
(kio, sauf RAM disponible qui concerne le système). Les pages fichier
`file_kib` peuvent notamment contenir des poids mappés ; ce compteur n'est
ni « mémoire libre », ni un compteur exclusif de poids. `na` indique une
mesure indisponible. Un instantané n'est pas un pic.

Avec une capture système Perfetto configurée pour
`com.pocketai.app.integration.v452`, les sections asynchrones PocketAI RAM
release, RAM check et GGUF and context load s'affichent sur la chronologie.
On peut les recouper avec les compteurs du processus et la pression système.
Les sections se ferment aussi si l'opération est annulée. Aucune trace n'est
envoyée par l'application. Les étiquettes ne contiennent ni chemin, ni nom de
modèle, ni texte de conversation.

Sur OnePlus : comparer le même GGUF, le même contexte et les mêmes invites,
trois passages à froid et trois à chaud. Noter temps au premier jeton,
jetons/s, RAM résidente, température, réponses correctes et stabilité.
N'intégrer un nouveau moteur ou profil que s'il apporte un gain au-delà
de la variabilité des mesures sans détériorer les autres critères.
