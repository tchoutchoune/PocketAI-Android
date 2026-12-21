# PocketAI : même Qwen3 8B, lecture des poids sur disque

Prototype de validation hôte, pas un APK. Le seul poids utilisé est le
Qwen3-8B-Q4_K_M d’Unsloth référencé dans PocketAI (5 027 784 512 octets).
Le moteur normal de PocketAI reste intact. Le test compare deux modes du
même moteur tiers, sur le même GGUF et les mêmes calculs CPU.

## Reproduire sur Linux

1. Obtenir le dépôt Horn-Studio/diskinfer-android au commit
   153acf1abf942ef6f7b76001824174e588000c3f. Appliquer verified-fd.patch
   à la racine du dépôt. Le patch ne rouvre jamais le chemin résolu du
   modèle : il reste sur le descripteur déjà autorisé et conserve le
   duplicata local si la lecture directe est indisponible.
2. Configurer avec
   `cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DDISKINFER_SRC=/chemin/disKinfer/src/llama.cpp-fork`
   puis `cmake --build build --target probe`.
3. Lancer `./compare.sh build/probe /chemin/Qwen3-8B-Q4_K_M.gguf`.
   Le programme vérifie le hachage du fichier. Il relève le RSS de pointe,
   le temps avant les premiers logits, le débit de génération, les
   octets lus par le moteur et l’identité des huit premiers tokens
   déterministes. Il ne valide pas toute la qualité du modèle.

La limite de 1 Gio désigne le tampon des poids, pas toute la RAM de
l’application. Le contexte, les buffers de calcul et Android ont leur
propre coût. ulimit -d borne les allocations privées sur Linux, pas le
cache du noyau ; le contrôle de RSS et l’exigence d’I/O directe sont
distincts. Aucun root, swap forcé, téléchargement sur téléphone ni copie
du fichier dans le moteur.

Avant intégration : CPU dans un processus applicatif séparé, descripteur
seekable transmis par l’interface Android, zéro option réseau, mémoire
réévaluée après déchargement, arrêt propre si la lecture échoue, comparatif
mmap/disque ARM64 sur le même appareil avec RSS/PSS et temps de réponse
à froid/à chaud. Stockage : huit tokens ne prédisent ni la température
ni la fluidité sur un vrai OnePlus.

## Premier résultat

Sur Linux x86_64, avec quatre threads CPU, contexte 512 et le GGUF exact :

| Mode du même moteur | Pic RSS | Vitesse de génération | Octets lus par le moteur |
| --- | ---: | ---: | ---: |
| mmap classique | 4,68 Gio | 8,50 tokens/s | non instrumenté |
| Disque, tampon 1 Gio | 1,10 Gio | 0,83 token/s | 40,17 Go |
| Disque, tampon 1,5 Gio, 768 Mio réservés aux poids fréquents et prélecture | 1,60 Gio | 1,48 token/s | 33,86 Go |

Les trois profils ont produit les huit mêmes identifiants de tokens sur
le même prompt, par décodage glouton. Le débit est mesuré sur sept pas de
décodage, pas sur une conversation longue ni sur Android. Le nombre
d’octets lus est un compteur logiciel et ne mesure pas l’activité
physique du stockage. Un contrôle séparé du PocketAI 4.5.4 compact a
réussi deux courts tours et relevé 4,55 Gio de pic RSS sur Linux ; cette
mesure utilise un autre programme et n’est pas le comparatif ci-dessus.
