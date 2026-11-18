const navShell = document.querySelector('.nav-shell');
const navToggle = document.querySelector('.nav-toggle');
const navLinks = document.querySelector('.nav-links');
const lightbox = document.querySelector('.lightbox');
const lightboxImage = lightbox.querySelector('img');
const lightboxCaption = lightbox.querySelector('figcaption');

function updateNavigation() {
    navShell.classList.toggle('scrolled', window.scrollY > 20);
}

navToggle.addEventListener('click', () => {
    const isOpen = navToggle.getAttribute('aria-expanded') === 'true';
    navToggle.setAttribute('aria-expanded', String(!isOpen));
    navLinks.classList.toggle('open', !isOpen);
    document.body.classList.toggle('menu-open', !isOpen);
});

navLinks.querySelectorAll('a').forEach((link) => {
    link.addEventListener('click', () => {
        navToggle.setAttribute('aria-expanded', 'false');
        navLinks.classList.remove('open');
        document.body.classList.remove('menu-open');
    });
});

const observer = new IntersectionObserver((entries) => {
    entries.forEach((entry) => {
        if (entry.isIntersecting) {
            entry.target.classList.add('visible');
            observer.unobserve(entry.target);
        }
    });
}, { threshold: 0.12 });

document.querySelectorAll('.reveal').forEach((element) => observer.observe(element));

document.querySelectorAll('.screen-card').forEach((card) => {
    card.addEventListener('click', () => {
        lightboxImage.src = card.dataset.full;
        lightboxImage.alt = card.querySelector('img').alt;
        lightboxCaption.textContent = card.dataset.title;
        lightbox.showModal();
    });
});

lightbox.querySelector('.lightbox-close').addEventListener('click', () => lightbox.close());
lightbox.addEventListener('click', (event) => {
    if (event.target === lightbox) lightbox.close();
});

fetch('https://api.github.com/repos/crim50n/oc-remote/releases/latest')
    .then((response) => response.ok ? response.json() : Promise.reject())
    .then((release) => {
        document.querySelectorAll('[data-release]').forEach((element) => {
            element.textContent = release.tag_name;
        });
    })
    .catch(() => {});

window.addEventListener('scroll', updateNavigation, { passive: true });
updateNavigation();
