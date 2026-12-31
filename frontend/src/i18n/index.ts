import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import LanguageDetector from 'i18next-browser-languagedetector';
import en from './en.json';
import fr from './fr.json';
import { getArgosLangCookie, setArgosLang } from '../lib/argosPrefs';

/**
 * Internationalisation FR/EN synchronisée sur le cookie partagé `argos_lang`
 * (et localStorage `i18nextLng` en repli) pour harmoniser la langue sur tous
 * les ports de la suite ARGOS.
 */
const initialArgosLang = getArgosLangCookie();

i18n
  .use(LanguageDetector)
  .use(initReactI18next)
  .init({
    resources: {
      en: { translation: en },
      fr: { translation: fr },
    },
    lng: initialArgosLang ?? undefined,
    fallbackLng: 'en',
    supportedLngs: ['en', 'fr'],
    interpolation: { escapeValue: false }, // React échappe déjà
    detection: {
      order: ['localStorage', 'navigator'],
      caches: ['localStorage'],
    },
  });

i18n.on('languageChanged', (lng) => {
  const short = lng.slice(0, 2);
  if (short === 'en' || short === 'fr') {
    setArgosLang(short);
  }
});

export default i18n;
